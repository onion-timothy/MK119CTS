package com.onionsoftware.mk119.commtestsuite.io.opcua;

import java.util.Locale;

/**
 * OPC UA target(NodeId 문자열)의 해석과 정규화. Milo 에 기대지 않는다 — 장비가 떠 있지 않아도
 * 검사기·Test Plan 편집기가 같은 규칙을 쓴다. 설계: docs/OPC_UA_SIMULATION_DESIGN.md §4.2·§4.3·§10.2
 * <pre>
 *   ns=2;s=Boiler1.Temperature   문자열 식별자. 대소문자를 가린다
 *   ns=2;i=1001                  숫자 식별자. 0 ~ 4294967295
 *   s=Boiler1.Temperature        ns 를 빼면 2 로 본다
 * </pre>
 * 같은 규칙이 static/js/cts-target-aid.js 에 있다. 문구까지 같게 둔다.
 */
public final class OpcUaNodeIds {
    private OpcUaNodeIds() {
    }

    /** CTS 노드가 사는 namespace. 0·1 은 표준·서버 로컬이다 */
    public static final int NAMESPACE = 2;

    public static final long MAX_NUMERIC = 4294967295L;

    /** 해석한 NodeId. 형식이 틀렸으면 {@link #error} 가 차 있다 */
    public static final class Parsed {
        public final int namespace;
        /** 문자열 식별자면 그 문자열, 숫자면 null */
        public final String text;
        /** 숫자 식별자면 그 값, 문자열이면 -1 */
        public final long number;
        public final String error;

        private Parsed(int namespace, String text, long number, String error) {
            this.namespace = namespace;
            this.text = text;
            this.number = number;
            this.error = error;
        }

        public boolean isString() {
            return text != null;
        }

        /** 저장·색인 표기. 형식이 틀렸으면 null */
        public String canonical() {
            if (error != null) return null;
            return "ns=" + namespace + ";" + (isString() ? "s=" + text : "i=" + number);
        }
    }

    /**
     * target 을 읽는다. 오류 문구는 Simulation target 검사가 그대로 낸다.
     */
    public static Parsed parse(String target) {
        if (target == null) return invalid("");
        String t = target.trim();
        String rest = t;
        int ns = NAMESPACE;
        String lower = t.toLowerCase(Locale.ROOT);
        if (lower.startsWith("nsu=")) return unsupported();
        if (lower.startsWith("ns=")) {
            int semi = t.indexOf(';');
            if (semi < 0) return invalid(t);
            String digits = t.substring(3, semi).trim();
            if (digits.isEmpty() || !digits.chars().allMatch(Character::isDigit) || digits.length() > 6) return invalid(t);
            ns = Integer.parseInt(digits);
            rest = t.substring(semi + 1).trim();
        }
        String restLower = rest.toLowerCase(Locale.ROOT);
        if (restLower.startsWith("g=") || restLower.startsWith("b=")) return unsupported();
        boolean isString = restLower.startsWith("s=");
        boolean isNumber = restLower.startsWith("i=");
        if (!isString && !isNumber) return invalid(t);
        if (ns != NAMESPACE) {
            return new Parsed(ns, null, -1,
                    "OPC UA target must be in namespace 2 (e.g. \"ns=2;s=Tag1\").");
        }
        String id = rest.substring(2).trim();
        if (isString) {
            if (id.isEmpty()) return invalid(t);
            return new Parsed(ns, id, -1, null);
        }
        if (id.isEmpty() || !id.chars().allMatch(Character::isDigit) || stripZeros(id).length() > 10
                || Long.parseLong(stripZeros(id)) > MAX_NUMERIC) {
            return new Parsed(ns, null, -1,
                    "Invalid OPC UA numeric identifier \"" + id + "\". Expected 0..4294967295.");
        }
        return new Parsed(ns, null, Long.parseLong(stripZeros(id)), null);
    }

    /**
     * 저장·색인 표기. {@code s=A} → {@code ns=2;s=A}, {@code ns=02;i=0010} → {@code ns=2;i=10}.
     * 읽을 수 없는 target 은 앞뒤 공백만 뗀다 — 형식 오류는 target 검사가 따로 알린다.
     */
    public static String canonical(String target) {
        if (target == null) return null;
        Parsed p = parse(target);
        String c = p.canonical();
        return c != null ? c : target.trim();
    }

    /** 형식 오류 문구. 맞으면 null */
    public static String error(String target) {
        return parse(target).error;
    }

    private static Parsed invalid(String t) {
        return new Parsed(NAMESPACE, null, -1,
                "Invalid OPC UA node id \"" + t + "\". Expected \"ns=2;s=<name>\" or \"ns=2;i=<number>\".");
    }

    private static Parsed unsupported() {
        return new Parsed(NAMESPACE, null, -1, "Only \"s=\" and \"i=\" node ids in namespace 2 are supported.");
    }

    private static String stripZeros(String digits) {
        int i = 0;
        while (i < digits.length() - 1 && digits.charAt(i) == '0') i++;
        return digits.substring(i);
    }
}
