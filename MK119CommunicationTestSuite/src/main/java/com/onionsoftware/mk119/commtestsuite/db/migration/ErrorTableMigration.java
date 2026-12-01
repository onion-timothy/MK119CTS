package com.onionsoftware.mk119.commtestsuite.db.migration;

import com.onionsoftware.mk119.commtestsuite.db.schema.DbKind;
import com.onionsoftware.mk119.commtestsuite.db.schema.SchemaInspector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.util.*;

/**
 * 예전 errors 한 테이블(모드 칸이 모두 한 행에)을 공통 errors + 모드 테이블로 옮긴다.
 * 설계: docs/ERROR_SCHEMA_REDESIGN.md §9
 * <p>
 * ddl-auto=update 가 모드 테이블을 먼저 만들어 둔다. 여기서는 데이터를 옮기고 errors 의 옛 칸을 지운다.
 * 옛 칸 timeout·garbage_length 는 NOT NULL 인데 새 엔터티가 모르므로, 남겨 두면 새 에러를 만들 때 INSERT 가 실패한다.
 * <p>
 * <b>DB 전용 SQL 이 있다</b>(FK·기본값 제약 지우기, 예약어 interval 감싸기). 그래서 DbPortabilityGuardTest 의
 * DIALECT_FILES 에 올라 있다.
 */
@Component
public class ErrorTableMigration {
    private static final Logger logger = LoggerFactory.getLogger("agent");

    /** 옮긴 뒤 지울 errors 의 옛 칸 */
    static final List<String> LEGACY_COLUMNS = Collections.unmodifiableList(Arrays.asList(
            "error_duration", "timeout", "garbage_length", "simulation_id", "error_value", "simulation_stop"));

    /** 모드 테이블. errors.mode 값(=ErrorMode 순서) 순 */
    static final List<String> MODE_TABLES = Collections.unmodifiableList(Arrays.asList(
            "error_discard", "error_timeout", "error_garbage", "error_disconnect", "error_simulation", "error_status"));

    private final JdbcTemplate jdbc;
    private final SchemaInspector schema;

    public ErrorTableMigration(JdbcTemplate jdbc, SchemaInspector schema) {
        this.jdbc = jdbc;
        this.schema = schema;
    }

    /** errors 에 남은 옛 칸 */
    public List<String> legacyColumns() {
        Map<String, SchemaInspector.Column> cols = schema.columns("errors");
        List<String> out = new ArrayList<>();
        if (cols == null) return out;
        for (String c : LEGACY_COLUMNS) if (cols.containsKey(c)) out.add(c);
        return out;
    }

    /**
     * 모드 테이블에 행이 없는 errors 행을 옮긴다. 옛 칸이 하나라도 없으면(이미 옮긴 뒤 지우는 중이었으면) 하지 않는다.
     * 옮길 수 없는 행은 ERROR 로그를 남기고 지운다 — 새 스키마에서는 읽기부터 실패해 목록 전체를 막는다.
     *
     * @return 옮긴 행 수
     */
    public int moveRows(DbKind kind) {
        if (legacyColumns().size() < LEGACY_COLUMNS.size()) return 0;

        // interval 이 NULL 인 옛 행은 0(스케줄되지 않음)으로. 새 엔터티는 int 라 NULL 을 읽지 못한다
        jdbc.update("UPDATE errors SET " + quote(kind, "interval") + " = 0 WHERE " + quote(kind, "interval") + " IS NULL");

        StringBuilder sql = new StringBuilder(
                "SELECT e.id, e.mode, e.device_id, e.error_duration, e.timeout, e.garbage_length, "
                        + "e.simulation_id, e.error_value, e.simulation_stop FROM errors e WHERE 1 = 1");
        for (String t : MODE_TABLES) {
            sql.append(" AND NOT EXISTS (SELECT 1 FROM ").append(t).append(" x WHERE x.error_id = e.id)");
        }
        sql.append(" ORDER BY e.id");

        int moved = 0;
        List<Integer> dropped = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(sql.toString())) {
            int id = ((Number) r.get("id")).intValue();
            Integer mode = asInt(r.get("mode"));
            String why = null;
            if (r.get("device_id") == null) why = "it has no device";
            else if (mode == null) why = "its mode is empty";
            else if (mode < 0 || mode > 4) why = "its mode " + mode + " is unknown";
            else if (mode == 4 && r.get("simulation_id") == null) why = "it is a SIMULATION error without a simulation";
            else if (mode == 4 && r.get("error_value") == null) why = "it is a SIMULATION error without a value";
            if (why != null) {
                logger.error("Error {} could not be moved to the new error tables because {}. It could never run, so it was deleted.", id, why);
                jdbc.update("DELETE FROM errors WHERE id = ?", id);
                dropped.add(id);
                continue;
            }
            int duration = asInt(r.get("error_duration")) == null || asInt(r.get("error_duration")) <= 0
                    ? 30 : Math.min(300, asInt(r.get("error_duration")));
            switch (mode) {
                case 0:
                    jdbc.update("INSERT INTO error_discard (error_id, duration_seconds) VALUES (?, ?)", id, duration);
                    break;
                case 1:
                    jdbc.update("INSERT INTO error_timeout (error_id, duration_seconds, delay_seconds) VALUES (?, ?, ?)",
                            id, duration, clamp(asInt(r.get("timeout")), 0, 10, 0));
                    break;
                case 2:
                    jdbc.update("INSERT INTO error_garbage (error_id, duration_seconds, length) VALUES (?, ?, ?)",
                            id, duration, clamp(asInt(r.get("garbage_length")), 1, 1024, 36));
                    break;
                case 3:
                    jdbc.update("INSERT INTO error_disconnect (error_id, duration_seconds) VALUES (?, ?)", id, duration);
                    break;
                default:
                    jdbc.update("INSERT INTO error_simulation (error_id, simulation_id, value, hold_seconds) VALUES (?, ?, ?, ?)",
                            id, asInt(r.get("simulation_id")), ((Number) r.get("error_value")).doubleValue(),
                            clamp(asInt(r.get("simulation_stop")), 0, 60, 0));
            }
            moved++;
        }
        if (!dropped.isEmpty()) logger.error("Deleted {} error(s) that could not be moved: {}", dropped.size(), dropped);
        return moved;
    }

    /**
     * errors 의 옛 칸을 지운다. 칸마다 "있으면 지운다" 라서 중간에 실패해도 다음 기동에 이어서 끝난다
     * (MariaDB 의 DDL 은 트랜잭션으로 되돌릴 수 없다).
     *
     * @return 지운 칸 수
     */
    public int dropLegacyColumns(DbKind kind) {
        List<String> legacy = legacyColumns();
        if (legacy.isEmpty()) return 0;
        // 칸을 가리키는 FK(simulation_id → simulations)를 먼저 지운다. 이름은 Hibernate 가 지었으므로 메타데이터로 찾는다
        for (String fk : foreignKeysOn("errors", legacy)) {
            jdbc.execute(kind == DbKind.SQLSERVER
                    ? "ALTER TABLE errors DROP CONSTRAINT " + fk
                    : "ALTER TABLE errors DROP FOREIGN KEY " + fk);
        }
        if (kind == DbKind.SQLSERVER) {
            // 칸에 기본값 제약이 있으면 DROP COLUMN 이 막힌다(1.x DDL 에는 없지만 손으로 만든 DB 를 생각해서)
            for (String c : legacy) {
                List<String> defaults = jdbc.queryForList(
                        "SELECT dc.name FROM sys.default_constraints dc JOIN sys.columns col "
                                + "ON col.object_id = dc.parent_object_id AND col.column_id = dc.parent_column_id "
                                + "WHERE dc.parent_object_id = OBJECT_ID('errors') AND col.name = ?", String.class, c);
                for (String d : defaults) jdbc.execute("ALTER TABLE errors DROP CONSTRAINT " + d);
            }
        }
        for (String c : legacy) jdbc.execute("ALTER TABLE errors DROP COLUMN " + c);
        return legacy.size();
    }

    /**
     * error_simulation.value 를 NOT NULL 로. 3.0 까지의 엔터티는 하위 클래스의 @AttributeOverride 를 Hibernate 가 무시해
     * NULL 을 허용하는 열로 만들었다. ddl-auto=update 는 이미 있는 열의 NULL 허용을 바꾸지 않는다.
     * 값이 빈 행은 실행할 수 없는 에러라(ValueErrorJob 이 쓸 값이 없다) ERROR 로그를 남기고 지운다.
     *
     * @return 고친 열 수(0 또는 1). 지운 에러 수는 로그로만 남긴다
     */
    public int requireSimulationValue(DbKind kind) {
        Map<String, SchemaInspector.Column> cols = schema.columns("error_simulation");
        SchemaInspector.Column col = cols == null ? null : cols.get("value");
        if (col == null || !col.nullable) return 0;
        List<Integer> empty = jdbc.queryForList(
                "SELECT error_id FROM error_simulation WHERE value IS NULL ORDER BY error_id", Integer.class);
        for (Integer id : empty) {
            logger.error("SIMULATION error {} has no value. It could never run, so it was deleted.", id);
            jdbc.update("DELETE FROM error_simulation WHERE error_id = ?", id);
            jdbc.update("DELETE FROM errors WHERE id = ?", id);
        }
        jdbc.execute(kind == DbKind.SQLSERVER
                ? "ALTER TABLE error_simulation ALTER COLUMN value FLOAT NOT NULL"
                : "ALTER TABLE error_simulation MODIFY value DOUBLE NOT NULL");
        return 1;
    }

    /** table 의 FK 중 columns 의 칸을 쓰는 것의 이름 */
    private List<String> foreignKeysOn(String table, List<String> columns) {
        Set<String> wanted = new HashSet<>();
        for (String c : columns) wanted.add(c.toLowerCase(Locale.ROOT));
        return jdbc.execute((ConnectionCallback<List<String>>) c -> {
            Set<String> names = new LinkedHashSet<>();
            DatabaseMetaData md = c.getMetaData();
            String schemaName;
            try {
                schemaName = c.getSchema();
            } catch (AbstractMethodError | Exception e) {
                schemaName = null;
            }
            for (String t : new String[]{table, table.toUpperCase(Locale.ROOT)}) {
                try (ResultSet rs = md.getImportedKeys(c.getCatalog(), schemaName, t)) {
                    while (rs.next()) {
                        String col = rs.getString("FKCOLUMN_NAME");
                        String name = rs.getString("FK_NAME");
                        if (col != null && name != null && wanted.contains(col.toLowerCase(Locale.ROOT))) names.add(name);
                    }
                }
            }
            return new ArrayList<>(names);
        });
    }

    /** 예약어 칸 이름을 DB 에 맞게 감싼다 */
    private static String quote(DbKind kind, String column) {
        return kind == DbKind.SQLSERVER ? "[" + column + "]" : "`" + column + "`";
    }

    private static Integer asInt(Object o) {
        return o == null ? null : ((Number) o).intValue();
    }

    private static int clamp(Integer v, int min, int max, int whenNull) {
        if (v == null) return whenNull;
        return Math.max(min, Math.min(max, v));
    }
}
