package com.onionsoftware.mk119.commtestsuite.web.bean;

import com.onionsoftware.mk119.commtestsuite.enums.OpcUaStatus;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/**
 * 에러를 만들거나 고칠 때 받는 값. 모든 모드의 칸을 다 갖지만, 그 모드에 없는 칸이 오면 검사가 막는다.
 * 수 칸은 Double 로 받는다 — 정수 칸에 소수가 오면 잘라 버리지 않고 검사가 알린다.
 * 설계: docs/ERROR_SCHEMA_REDESIGN.md §6.2
 */
@Getter
@Setter
public class ErrorForm {
    private String mode;
    private Double frequency;
    private Double interval;
    private Double enabled;
    private Double durationSeconds;
    private Double delaySeconds;
    private Double length;
    private Double simulationId;
    /** 일괄 등록·복사는 시뮬레이션을 이름으로 가리킨다 */
    private String simulationName;
    private Double value;
    private Double holdSeconds;
    private Double statusCode;
    /** statusCode 를 글자로 받았을 때 그 글자(모르는 이름을 문구에 그대로 보인다). 칸이 아니다 */
    private String statusCodeText;

    /** 칸 이름 — 검사 문구와 JS(cts-error-rules.js)의 FIELDS 와 같다 */
    public static final String[] FIELDS = {"durationSeconds", "delaySeconds", "length",
            "simulationId", "simulationName", "value", "holdSeconds", "statusCode"};

    /** 일괄 등록 엑셀이 받는 열 — batchAddErrors.html 의 COLUMNS 와 같다(새 이름만) */
    public static final java.util.List<String> COLUMNS = java.util.Collections.unmodifiableList(java.util.Arrays.asList(
            "mode", "frequency", "interval", "enabled", "durationSeconds", "delaySeconds", "length",
            "simulationName", "value", "holdSeconds", "statusCode"));

    /** 행에서 받지 않는 첫 열. 없으면 null — 옛 열 이름(errorDuration 등)이 조용히 버려지지 않게 알린다 */
    public static String unknownColumn(Map<String, Object> row) {
        for (String k : row.keySet()) if (!COLUMNS.contains(k)) return k;
        return null;
    }

    /** 모드 칸의 값(있으면). 남는 칸 검사가 쓴다 */
    public Object field(String name) {
        switch (name) {
            case "durationSeconds": return durationSeconds;
            case "delaySeconds": return delaySeconds;
            case "length": return length;
            case "simulationId": return simulationId;
            case "simulationName": return blank(simulationName) ? null : simulationName;
            case "value": return value;
            case "holdSeconds": return holdSeconds;
            case "statusCode": return statusCode;
            default: throw new IllegalArgumentException(name);
        }
    }

    /**
     * REST 본문 또는 일괄 등록 엑셀 한 행. 빈 칸은 null, 수로 읽을 수 없는 값은 NaN(검사가 "수가 아니다" 로 알린다).
     * statusCode 는 이름(Bad_SensorFailure)도 받는다. cts-error-rules.js 의 formFromRow 와 같다.
     */
    public static ErrorForm fromRow(Map<String, Object> r) {
        ErrorForm f = new ErrorForm();
        f.mode = text(r.get("mode"));
        f.frequency = num(r.get("frequency"));
        f.interval = num(r.get("interval"));
        f.enabled = num(r.get("enabled"));
        f.durationSeconds = num(r.get("durationSeconds"));
        f.delaySeconds = num(r.get("delaySeconds"));
        f.length = num(r.get("length"));
        f.simulationId = num(r.get("simulationId"));
        f.simulationName = text(r.get("simulationName"));
        f.value = num(r.get("value"));
        f.holdSeconds = num(r.get("holdSeconds"));
        Object sc = r.get("statusCode");
        String scText = text(sc);
        if (scText != null) {
            OpcUaStatus named = null;
            for (OpcUaStatus s : OpcUaStatus.values()) if (s.name().equals(scText)) named = s;
            f.statusCode = named != null ? (double) named.code : num(sc);
            if (!(sc instanceof Number)) f.statusCodeText = scText;
        }
        return f;
    }

    static boolean blank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String text(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static Double num(Object o) {
        if (o == null) return null;
        if (o instanceof Number) return ((Number) o).doubleValue();
        String s = o.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }
}
