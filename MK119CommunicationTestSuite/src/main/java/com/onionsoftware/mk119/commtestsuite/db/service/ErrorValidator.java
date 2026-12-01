package com.onionsoftware.mk119.commtestsuite.db.service;

import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;
import com.onionsoftware.mk119.commtestsuite.enums.OpcUaStatus;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.web.bean.ErrorForm;

import java.util.*;

/**
 * 에러 하나의 검사. 만들기·고치기·일괄 등록·복사가 모두 이것을 지난다.
 * <p>
 * 같은 규칙이 static/js/cts-error-rules.js 에 있다. 문구와 검사 순서까지 같게 둔다 —
 * 공용 사례 src/test/resources/error-cases.json 을 Java(ErrorValidatorTest)와 JS(tools/check-error-rules.sh)가 같이 돈다.
 * 규칙은 에러 편집기를 기준으로 한다. 설계: docs/ERROR_SCHEMA_REDESIGN.md §7
 */
public final class ErrorValidator {

    /** 검사에 필요한 장비 쪽 사실 */
    public static final class Context {
        final Protocol protocol;
        /** 이 장비의 시뮬레이션 id → 이름 */
        final Map<Integer, String> simulations;
        /** 고치는 중이면 원래 모드, 만들 때는 null */
        final ErrorMode existingMode;

        public Context(Protocol protocol, Map<Integer, String> simulations, ErrorMode existingMode) {
            this.protocol = protocol;
            this.simulations = simulations == null ? Collections.emptyMap() : simulations;
            this.existingMode = existingMode;
        }
    }

    private static final Map<ErrorMode, Set<String>> ALLOWED = new EnumMap<>(ErrorMode.class);

    static {
        Set<String> system = set("durationSeconds");
        ALLOWED.put(ErrorMode.DISCARD, system);
        ALLOWED.put(ErrorMode.DISCONNECT, system);
        ALLOWED.put(ErrorMode.TIMEOUT, set("durationSeconds", "delaySeconds"));
        ALLOWED.put(ErrorMode.GARBAGE, set("durationSeconds", "length"));
        ALLOWED.put(ErrorMode.SIMULATION, set("simulationId", "simulationName", "value", "holdSeconds"));
        ALLOWED.put(ErrorMode.STATUS, set("simulationId", "simulationName", "value", "holdSeconds", "statusCode"));
    }

    private ErrorValidator() {
    }

    /**
     * STATUS 를 걸 수 있는 프로토콜. 노드 품질(StatusCode)이 있는 OPC UA 뿐이다(docs/OPC_UA_SIMULATION_DESIGN.md §7.3).
     * JS 의 supportsStatus 와 같다.
     */
    public static boolean supportsStatus(Protocol protocol) {
        return protocol == Protocol.OPC_UA;
    }

    /** 문제가 없으면 null, 있으면 첫 문제의 문구(영어, 화면에 그대로 보인다) */
    public static String validate(ErrorForm f, Context ctx) {
        if (f.getMode() == null || f.getMode().trim().isEmpty()) return "Missing mode.";
        ErrorMode mode = modeOf(f.getMode());
        if (mode == null) return "Invalid mode \"" + f.getMode().trim() + "\".";
        if (ctx.existingMode != null && ctx.existingMode != mode) return "The mode of an error cannot be changed.";

        if (!intIn(f.getFrequency(), 0, 100)) return "Frequency must be 0 to 100.";
        if (!intIn(f.getInterval(), 1, Integer.MAX_VALUE)) return "Interval must be 1 second or more.";
        if (f.getEnabled() != null && !intIn(f.getEnabled(), 0, 1)) return "Enabled must be 0 or 1.";

        Set<String> allowed = ALLOWED.get(mode);
        for (String name : ErrorForm.FIELDS) {
            if (f.field(name) != null && !allowed.contains(name)) {
                return "Field \"" + name + "\" does not apply to " + mode.name() + " errors.";
            }
        }

        if (mode.isSystem()) {
            if (!intIn(f.getDurationSeconds(), 1, 300)) return "Duration must be 1 to 300 seconds.";
            if (mode == ErrorMode.TIMEOUT && !intIn(f.getDelaySeconds(), 0, 10)) return "Delay must be 0 to 10 seconds.";
            if (mode == ErrorMode.GARBAGE && !intIn(f.getLength(), 1, 1024)) return "Length must be 1 to 1024 bytes.";
            if (ctx.protocol == Protocol.DB) return "DB devices support SIMULATION errors only.";
            return null;
        }

        // 값 에러(SIMULATION·STATUS)
        if (f.getSimulationId() != null) {
            Double id = f.getSimulationId();
            if (!isInt(id) || !ctx.simulations.containsKey(id.intValue())) {
                return "Simulation " + fmt(id) + " does not belong to this device.";
            }
        } else if (f.getSimulationName() != null && !f.getSimulationName().trim().isEmpty()) {
            if (!ctx.simulations.containsValue(f.getSimulationName().trim())) {
                return "Simulation \"" + f.getSimulationName().trim() + "\" does not exist on this device.";
            }
        } else {
            return "Choose a simulation for the error.";
        }

        if (mode == ErrorMode.SIMULATION) {
            if (f.getValue() == null || f.getValue().isNaN() || f.getValue().isInfinite()) return "Error value must be a number.";
            if (f.getHoldSeconds() != null && !intIn(f.getHoldSeconds(), 0, 60)) return "Hold must be 0 to 60 seconds.";
            if (ctx.protocol == Protocol.DB && f.getHoldSeconds() != null && f.getHoldSeconds() > 0) {
                return "DB devices cannot hold a value. Set hold to 0.";
            }
            return null;
        }

        // STATUS: 값은 비워도 된다(지금 값을 그대로 잠근다)
        if (f.getValue() != null && (f.getValue().isNaN() || f.getValue().isInfinite())) return "Error value must be a number.";
        if (!intIn(f.getHoldSeconds(), 1, 60)) return "Hold must be 1 to 60 seconds.";
        if (f.getStatusCode() == null) return "Choose a status code.";
        if (!isInt(f.getStatusCode()) || OpcUaStatus.ofCode(f.getStatusCode().longValue()) == null) {
            if (f.getStatusCodeText() != null) return "Unknown status code \"" + f.getStatusCodeText() + "\".";
            return "Unknown status code " + fmt(f.getStatusCode()) + ".";
        }
        if (!supportsStatus(ctx.protocol)) return "STATUS errors are for OPC UA devices only.";
        return null;
    }

    /** 대소문자·앞뒤 공백을 가리지 않는다. 모르면 null */
    public static ErrorMode modeOf(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toUpperCase(Locale.ROOT);
        for (ErrorMode m : ErrorMode.values()) if (m.name().equals(s)) return m;
        return null;
    }

    private static boolean isInt(Double v) {
        return v != null && !v.isNaN() && !v.isInfinite() && v == Math.rint(v);
    }

    private static boolean intIn(Double v, long min, long max) {
        return isInt(v) && v >= min && v <= max;
    }

    /** 문구 속 수. 정수면 소수점 없이(JS 의 String(n) 과 같게) */
    private static String fmt(Double v) {
        if (isInt(v) && Math.abs(v) < 1e15) return Long.toString(v.longValue());
        return String.valueOf(v);
    }

    private static Set<String> set(String... names) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(names)));
    }
}
