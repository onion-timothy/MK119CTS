package com.onionsoftware.mk119.commtestsuite.io.netty.serverData;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.protocol.Definition;
import com.onionsoftware.mk119.commtestsuite.protocol.DefinitionRegistry;

/**
 * "MK119 가 그 장비 프로토콜로 그 target 을 쓸 수 있는가". CTS 핸들러가 실제로 쓰는 것을 기준으로 한다
 * (docs/OPC_UA_SIMULATION_DESIGN.md §6.6). OPC UA 게이트웨이가 하위 장비 노드의 읽기 전용을 정할 때 쓴다 —
 * 같은 값을 두 길(장비 프로토콜, OPC UA)로 읽고 쓸 때 결과가 같게 하려는 것이다.
 * <pre>
 *   MODBUS      1_(Coil, FC5)·3_(Holding, FC6·FC16) 쓰기, 2_·4_ 읽기 전용
 *   XGT_PLC     전부 쓰기
 *   SNMP·BACNET·ETHERNET_IP   등록된 target 쓰기
 *   OPC_AGENT   읽기 전용 (쓰기 요청이 없다)
 *   DAEYUN_RCU  @RCUDI·@RCUAI 읽기 전용, RS 본문은 정의의 writable
 *   GENERIC     정의의 TargetInfo.writable
 *   DB          읽기 전용 (ServerData 가 없다)
 * </pre>
 * 사람 쪽 쓰기(편집기·REST·Test Plan)와 시뮬레이션은 이 판정과 상관없이 쓴다.
 */
public final class ProtocolWritability {
    private ProtocolWritability() {
    }

    public static boolean isClientWritable(Device device, String target) {
        if (device == null || device.getProtocol() == null || target == null) return false;
        Protocol p = device.getProtocol();
        String t = ServerDataCells.canonical(p, target);
        switch (p) {
            case MODBUS:
                return t.startsWith("1_") || t.startsWith("3_");
            case XGT_PLC:
            case SNMP:
            case BACNET:
            case ETHERNET_IP:
                return true;
            case DAEYUN_RCU:
                if (t.startsWith("@RCUDI_") || t.startsWith("@RCUAI_")) return false;
                return definitionWritable(device, t);
            case GENERIC:
                return definitionWritable(device, t);
            default:
                return false;
        }
    }

    private static boolean definitionWritable(Device device, String target) {
        DefinitionRegistry registry = DefinitionRegistry.current();
        Definition def = registry == null ? null : registry.forDevice(device);
        Definition.TargetInfo info = def == null ? null : def.targetInfo(target);
        return info != null && info.writable;
    }
}
