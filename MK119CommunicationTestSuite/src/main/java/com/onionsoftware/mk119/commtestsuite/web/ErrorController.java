package com.onionsoftware.mk119.commtestsuite.web;

import com.onionsoftware.mk119.commtestsuite.db.bean.error.DeviceError;
import com.onionsoftware.mk119.commtestsuite.db.service.AllOrNothing;
import com.onionsoftware.mk119.commtestsuite.db.service.BatchRefusedException;
import com.onionsoftware.mk119.commtestsuite.db.service.ErrorService;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServer;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import com.onionsoftware.mk119.commtestsuite.web.bean.ErrorForm;
import com.onionsoftware.mk119.commtestsuite.web.bean.ErrorStateStats;
import com.onionsoftware.mk119.commtestsuite.web.bean.ErrorView;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.persistence.EntityNotFoundException;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 에러 REST API. 옛 동사형 /api/error/* 를 대신한다.
 * <p>
 * 실패 응답은 {@code {ok: false, error}} 이다(Test Plan API 와 같다). 검사 문구는 ErrorValidator 가 정한다.
 * 설계: docs/ERROR_SCHEMA_REDESIGN.md §6
 */
@RestController
@RequestMapping(value = "/api/errors")
@RequiredArgsConstructor
public class ErrorController {
    private final ErrorService errorService;
    private final AllOrNothing allOrNothing;
    private final IOServerInstances ioServerInstances;

    /** 장비의 에러 목록(device), 또는 한 시뮬레이션을 대상으로 한 값 에러(simulation — 시뮬레이션 삭제 확인 창) */
    @GetMapping
    public ResponseEntity<?> list(@RequestParam(required = false) Integer device,
                                  @RequestParam(required = false) Integer simulation) {
        List<DeviceError> errors;
        if (device != null) errors = errorService.selectErrorsByDeviceId(device);
        else if (simulation != null) errors = errorService.selectErrorsBySimulationId(simulation);
        else return bad("Give device or simulation.");
        return ResponseEntity.ok(errors.stream().map(ErrorView::of).collect(Collectors.toList()));
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> get(@PathVariable Integer id) {
        try {
            return ResponseEntity.ok(ErrorView.of(errorService.selectErrorById(id)));
        } catch (EntityNotFoundException e) {
            return notFound(id);
        }
    }

    /** 모드별 점유 통계. 서버가 떠 있지 않으면 빈 통계 */
    @GetMapping("/stats")
    public ErrorStateStats stats(@RequestParam Integer device) {
        IOServer server = ioServerInstances.getServers().get(device);
        return server == null ? new ErrorStateStats() : server.getErrorStateStats();
    }

    /** 만들기. 본문은 ErrorForm 에 deviceId 를 더한 것 */
    @PostMapping
    public ResponseEntity<?> create(@RequestBody Map<String, Object> body) {
        Object deviceId = body.get("deviceId");
        if (!(deviceId instanceof Number)) return bad("Missing deviceId.");
        Map<String, Object> rest = new LinkedHashMap<>(body);
        rest.remove("deviceId");
        try {
            DeviceError e = errorService.create(((Number) deviceId).intValue(), formOf(rest));
            return ResponseEntity.ok(ErrorView.of(e));
        } catch (ErrorService.InvalidErrorException e) {
            return bad(e.getMessage());
        } catch (EntityNotFoundException e) {
            return bad("Device " + deviceId + " does not exist.");
        }
    }

    /** 고치기. mode 는 바꿀 수 없다 */
    @PutMapping("/{id}")
    public ResponseEntity<?> update(@PathVariable Integer id, @RequestBody Map<String, Object> body) {
        Map<String, Object> rest = new LinkedHashMap<>(body);
        rest.remove("id");
        rest.remove("deviceId");
        try {
            return ResponseEntity.ok(ErrorView.of(errorService.update(id, formOf(rest))));
        } catch (ErrorService.InvalidErrorException e) {
            return bad(e.getMessage());
        } catch (EntityNotFoundException e) {
            return notFound(id);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@PathVariable Integer id) {
        errorService.deleteError(id);
        return ok();
    }

    /** 여러 에러 삭제 {@code {"ids": [...]}}. 한 트랜잭션이고 하나라도 실패하면 아무것도 지우지 않는다 */
    @PostMapping("/bulk/delete")
    public ResponseEntity<?> deleteMany(@RequestBody Map<String, Object> body) {
        List<Integer> ids = BulkRequest.ids(body, "No errors selected.");
        BatchRefusedException.throwIfAny(missing(ids));
        return ResponseEntity.ok(allOrNothing.run(() -> {
            for (Integer id : ids) errorService.deleteError(id);
            return BulkRequest.result("deleted", ids.size());
        }));
    }

    /** 여러 에러 켜기/끄기 {@code {"items": [{"id", "enabled"}]}}. 한 트랜잭션이고 스케줄은 커밋 뒤에 건다 */
    @PostMapping("/bulk/enabled")
    public ResponseEntity<?> setEnabledMany(@RequestBody Map<String, Object> body) {
        List<String> problems = new ArrayList<>();
        Map<Integer, Integer> items = BulkRequest.enabled(body, "Error", "No errors selected.", problems);
        problems.addAll(missing(new ArrayList<>(items.keySet())));
        BatchRefusedException.throwIfAny(problems);
        return ResponseEntity.ok(allOrNothing.run(() -> {
            items.forEach((id, enabled) -> errorService.setEnabled(id, enabled));
            return BulkRequest.result("updated", items.size());
        }));
    }

    private List<String> missing(List<Integer> ids) {
        List<String> out = new ArrayList<>();
        for (Integer id : ids) {
            try {
                errorService.selectErrorById(id);
            } catch (EntityNotFoundException e) {
                out.add("Error " + id + " does not exist.");
            }
        }
        return out;
    }

    /** 켜고 끄기 {@code {"enabled": 0|1}} */
    @PutMapping("/{id}/enabled")
    public ResponseEntity<?> setEnabled(@PathVariable Integer id, @RequestBody Map<String, Object> body) {
        Object v = body.get("enabled");
        if (!(v instanceof Number)) return bad("Enabled must be 0 or 1.");
        try {
            errorService.setEnabled(id, ((Number) v).intValue());
            return ok();
        } catch (ErrorService.InvalidErrorException e) {
            return bad(e.getMessage());
        } catch (EntityNotFoundException e) {
            return notFound(id);
        }
    }

    /**
     * 다른 장비로 deploy {@code {"errorIds": [...], "targetDeviceIds": [...]}}.
     * 하나라도 걸리면 아무것도 넣지 않고 400 {error, problems}(BatchRefusedAdvice). 스케줄은 커밋 뒤에 건다
     */
    @PostMapping("/deploy")
    public ResponseEntity<?> deploy(@RequestBody Map<String, Object> body) {
        List<Integer> errorIds = ints(body.get("errorIds"));
        List<Integer> targets = ints(body.get("targetDeviceIds"));
        if (errorIds.isEmpty()) return bad("Choose errors to deploy.");
        if (targets.isEmpty()) return bad("Choose devices to deploy to.");
        return ResponseEntity.ok(allOrNothing.run(() -> errorService.deploy(errorIds, targets)));
    }

    /** 일괄 등록 검사 {@code {"deviceId", "errors": [행…]}}. 행마다 error 칸을 붙여 돌려준다 */
    @PostMapping("/batch/validate")
    public ResponseEntity<?> validateBatch(@RequestBody Map<String, Object> body) {
        Object deviceId = body.get("deviceId");
        if (!(deviceId instanceof Number)) return bad("Missing deviceId.");
        try {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("errors", errorService.validateBatch(((Number) deviceId).intValue(), rows(body.get("errors"))));
            return ResponseEntity.ok(out);
        } catch (EntityNotFoundException e) {
            return bad("Device " + deviceId + " does not exist.");
        }
    }

    /** 일괄 등록. 다시 검사하고, 하나라도 걸리면 아무것도 넣지 않는다 */
    @PostMapping("/batch")
    public ResponseEntity<?> insertBatch(@RequestBody Map<String, Object> body) {
        Object deviceId = body.get("deviceId");
        if (!(deviceId instanceof Number)) return bad("Missing deviceId.");
        try {
            int id = ((Number) deviceId).intValue();
            List<Map<String, Object>> rows = rows(body.get("errors"));
            // 한 트랜잭션으로 넣고 스케줄은 커밋 뒤에 건다. 하나라도 걸리면 400 {error, problems}(BatchRefusedAdvice)
            return ResponseEntity.ok(allOrNothing.run(() -> errorService.insertBatch(id, rows)));
        } catch (EntityNotFoundException e) {
            return bad("Device " + deviceId + " does not exist.");
        }
    }

    // ── 도우미 ──

    /**
     * JSON 본문을 폼으로. 모르는 칸은 "남는 칸" 으로 알려야 하므로 Jackson 으로 바로 받지 않는다.
     * 수 칸에 수가 아닌 값이 오면 NaN 으로 두어 검사가 알린다.
     */
    static ErrorForm formOf(Map<String, Object> body) {
        ErrorForm f = ErrorForm.fromRow(body);
        Set<String> known = new HashSet<>(Arrays.asList("mode", "frequency", "interval", "enabled"));
        known.addAll(Arrays.asList(ErrorForm.FIELDS));
        for (String k : body.keySet()) {
            if (!known.contains(k)) throw new ErrorService.InvalidErrorException("Unknown field \"" + k + "\".");
        }
        return f;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o instanceof List) for (Object r : (List<Object>) o) if (r instanceof Map) out.add((Map<String, Object>) r);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> ints(Object o) {
        List<Integer> out = new ArrayList<>();
        if (o instanceof List) for (Object v : (List<Object>) o) if (v instanceof Number) out.add(((Number) v).intValue());
        return out;
    }

    private static ResponseEntity<?> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return ResponseEntity.ok(m);
    }

    private static ResponseEntity<?> bad(String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", message);
        return ResponseEntity.badRequest().body(m);
    }

    private static ResponseEntity<?> notFound(Integer id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", "Error " + id + " does not exist.");
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(m);
    }
}
