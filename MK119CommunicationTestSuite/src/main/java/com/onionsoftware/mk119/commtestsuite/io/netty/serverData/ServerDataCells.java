package com.onionsoftware.mk119.commtestsuite.io.netty.serverData;

import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * target 이 실제로 차지하는 저장 칸. 프로토콜만으로 계산한다.
 * <p>
 * lock 판정(ServerData)과 Test Plan 편집기가 같은 함수를 쓴다. 장비가 떠 있지 않아도
 * 편집기는 칸을 그려야 하므로 ServerData 인스턴스 없이 계산할 수 있어야 한다.
 * <pre>
 *   MODBUS      레지스터 / 비트 한 칸. FC3/FC4 는 dataType 폭만큼 (UI32 → 3_10, 3_11)
 *   XGT_PLC     byte 번지. W 는 2칸, D 는 4칸 (%DW10 → %DB20, %DB21)
 *   ETHERNET_IP 태그 이름 (REAL@TAG1 → TAG1)
 *   OPC_UA      NodeId 한 칸 (s=A → ns=2;s=A). 노드 하나가 값 하나다
 *   그 밖       target 그대로
 * </pre>
 */
public final class ServerDataCells {
    private ServerDataCells() {
    }

    /**
     * 등록된 Simulation target 에만 쓸 수 있는 프로토콜(Test Plan A4, REST 쓰기). 값이 target 이름의 맵에 살거나
     * Simulation 이 곧 object·태그·노드라 등록하지 않은 이름에는 쓸 자리가 없다(docs/OPC_UA_SIMULATION_DESIGN.md §10.1).
     */
    public static final java.util.Set<Protocol> SIMULATION_DEFINED_TARGETS = java.util.Collections.unmodifiableSet(
            java.util.EnumSet.of(Protocol.SNMP, Protocol.BACNET, Protocol.ETHERNET_IP, Protocol.OPC_UA));

    /**
     * target 하나에 Simulation 하나, 타입 하나인 프로토콜(Test Plan A6, 중복 등록 검사). 태그·노드의 타입이 곧 계약이라
     * 다른 타입으로 쓰거나 같은 target 을 두 번 등록하지 않는다.
     */
    public static final java.util.Set<Protocol> SINGLE_TYPE_TARGETS = java.util.Collections.unmodifiableSet(
            java.util.EnumSet.of(Protocol.ETHERNET_IP, Protocol.OPC_UA));

    /**
     * target 의 내부 표기. 번지 숫자의 앞자리 0 을 떼고, XGT 는 대문자, EtherNet/IP 는 태그 이름,
     * OPC UA 는 {@code ns=2;s=…}/{@code ns=2;i=…} 로 맞춘 NodeId(문자열 식별자의 대소문자는 그대로).
     */
    public static String canonical(Protocol protocol, String target) {
        if (target == null) return null;
        if (protocol == Protocol.XGT_PLC) return normalizeAddress(protocol, target).toUpperCase(Locale.ROOT);
        if (protocol == Protocol.ETHERNET_IP) return EthernetIPTypes.tagOf(target);
        if (protocol == Protocol.OPC_UA) return com.onionsoftware.mk119.commtestsuite.io.opcua.OpcUaNodeIds.canonical(target);
        return normalizeAddress(protocol, target);
    }

    /**
     * 숫자 번지의 앞자리 0 을 뗀다. 3_000 → 3_0, %MW0100 → %MW100, 1.3.06.1 → 1.3.6.1.
     * <p>
     * 같은 번지를 3_000 과 3_0 두 이름으로 부르면 칸을 이름으로 찾는 곳(화면 깜빡임, lock, 색인)이
     * 서로 다른 칸으로 본다. 저장할 때와 내부 표기 모두 이 형태로 맞춘다.
     * 숫자 자리를 읽을 수 없는 target 은 그대로 둔다 — 형식 오류는 target 검증이 따로 알린다.
     * <pre>
     *   MODBUS      &lt;fc&gt;_&lt;address&gt;          두 자리 모두
     *   XGT_PLC     %&lt;block&gt;&lt;size&gt;&lt;address&gt;  address (글자 대소문자는 그대로)
     *   OPC_AGENT   &lt;index&gt;
     *   DAEYUN_RCU  @RCUDI_&lt;n&gt; / @RCUAI_&lt;n&gt;   채널만. 정의 타겟 이름은 그대로
     *   BACNET      &lt;object_type&gt; &lt;instance&gt;  instance
     *   SNMP        OID 의 각 자리
     *   그 밖       그대로 (GENERIC 은 정의의 이름, EtherNet/IP 는 태그, DB 는 SQL)
     * </pre>
     */
    public static String normalizeAddress(Protocol protocol, String target) {
        if (target == null || protocol == null) return target;
        try {
            switch (protocol) {
                case MODBUS: {
                    int us = target.indexOf('_');
                    if (us <= 0 || us != target.lastIndexOf('_')) return target;
                    return number(target.substring(0, us)) + "_" + number(target.substring(us + 1));
                }
                case XGT_PLC:
                    if (target.length() < 4 || target.charAt(0) != '%') return target;
                    return target.substring(0, 3) + number(target.substring(3));
                case OPC_AGENT:
                    return number(target);
                case DAEYUN_RCU: {
                    String upper = target.toUpperCase(Locale.ROOT);
                    if (!upper.startsWith("@RCUDI_") && !upper.startsWith("@RCUAI_")) return target;
                    return target.substring(0, 7) + number(target.substring(7));
                }
                case BACNET: {
                    String[] tk = target.trim().split("\\s+");
                    if (tk.length != 2) return target;
                    return tk[0] + " " + number(tk[1]);
                }
                case SNMP: {
                    boolean dot = target.startsWith(".");
                    String[] arcs = (dot ? target.substring(1) : target).split("\\.", -1);
                    if (arcs.length < 2) return target;
                    StringBuilder out = new StringBuilder(dot ? "." : "");
                    for (int i = 0; i < arcs.length; i++) {
                        if (i > 0) out.append('.');
                        out.append(number(arcs[i]));
                    }
                    return out.toString();
                }
                default:
                    return target;
            }
        } catch (NumberFormatException e) {
            return target;
        }
    }

    /** 숫자만으로 된 자리의 앞자리 0 을 뗀다. 부호·공백·소수점이 섞이면 번지가 아니므로 예외. */
    private static String number(String digits) {
        if (digits.isEmpty()) throw new NumberFormatException("empty");
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') throw new NumberFormatException(digits);
        }
        // long 범위를 넘는 자리(SNMP OID 의 큰 숫자)도 있으니 파싱 대신 0 만 떼어낸다
        int i = 0;
        while (i < digits.length() - 1 && digits.charAt(i) == '0') i++;
        return digits.substring(i);
    }

    /**
     * 칸 목록. 형식을 읽을 수 없으면 target 한 칸으로 본다 — 형식 오류는 target 검증이 따로 알린다.
     */
    public static List<String> of(Protocol protocol, String target, DataType dataType) {
        String t = canonical(protocol, target);
        if (t == null) return Collections.emptyList();
        try {
            if (protocol == Protocol.MODBUS && t.contains("_")) {
                String[] tk = t.split("_");
                int fc = Integer.parseInt(tk[0]);
                int reg = Integer.parseInt(tk[1]);
                int span = 1;
                if ((fc == 3 || fc == 4) && dataType != null) {
                    span = Math.max(1, dataType.getByteCount() / 2);   // 레지스터 한 칸 = 2 bytes
                }
                List<String> out = new ArrayList<>(span);
                for (int i = 0; i < span; i++) out.add(fc + "_" + (reg + i));
                return out;
            }
            if (protocol == Protocol.XGT_PLC && t.length() >= 3) {
                char block = t.charAt(1);          // M, D, P, K, S, U
                char size = t.charAt(2);           // B, W, D
                int addr = Integer.parseInt(t.substring(3));
                int offset, span;
                if (size == 'B') { offset = addr; span = 1; }
                else if (size == 'W') { offset = addr * 2; span = 2; }
                else if (size == 'D') { offset = addr * 4; span = 4; }
                else return Collections.singletonList(t);
                // 스냅샷·화면이 byte 단위(%<block>B<idx>)로 보여 주므로 그 형식으로 낸다
                List<String> out = new ArrayList<>(span);
                for (int i = 0; i < span; i++) out.add("%" + block + "B" + (offset + i));
                return out;
            }
        } catch (RuntimeException e) {
            // 번지를 읽을 수 없는 target
        }
        return Collections.singletonList(t);
    }

    /** ServerData 종류가 쓰는 프로토콜. */
    static Protocol protocolOf(ServerData sd) {
        if (sd instanceof ModbusData) return Protocol.MODBUS;
        if (sd instanceof XGTData) return Protocol.XGT_PLC;
        if (sd instanceof EthernetIPData) return Protocol.ETHERNET_IP;
        if (sd instanceof OpcUaData) return Protocol.OPC_UA;
        if (sd instanceof DaeyunData) return Protocol.DAEYUN_RCU;
        if (sd instanceof SnmpData) return Protocol.SNMP;
        if (sd instanceof OPCAgentData) return Protocol.OPC_AGENT;
        if (sd instanceof BACnetData) return Protocol.BACNET;
        if (sd instanceof GenericData) return Protocol.GENERIC;
        return null;
    }
}
