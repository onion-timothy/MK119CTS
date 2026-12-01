package com.onionsoftware.mk119.commtestsuite.io.netty.serverData;

import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 저장 칸 계산. lock 판정과 Test Plan 편집기가 같은 결과를 봐야 한다. */
class ServerDataCellsTest {
    @Test
    void modbus() {
        assertEquals(Collections.singletonList("3_10"), ServerDataCells.of(Protocol.MODBUS, "3_10", DataType.UI16AB));
        assertEquals(Arrays.asList("3_10", "3_11"), ServerDataCells.of(Protocol.MODBUS, "3_10", DataType.UI32AD));
        assertEquals(Arrays.asList("4_0", "4_1", "4_2", "4_3"), ServerDataCells.of(Protocol.MODBUS, "4_0", DataType.FP64AH));
        assertEquals(Collections.singletonList("1_3"), ServerDataCells.of(Protocol.MODBUS, "1_3", null));
        assertEquals(Collections.singletonList("x_y"), ServerDataCells.of(Protocol.MODBUS, "x_y", null));   // 읽을 수 없으면 그대로
    }

    @Test
    void opcUaNodeIdIsOneCellInCanonicalForm() {
        // docs/OPC_UA_SIMULATION_DESIGN.md §4.3: ns 를 빼도 같은 노드, 앞자리 0·공백은 뗀다, 문자열 식별자의 대소문자는 가린다
        assertEquals(Collections.singletonList("ns=2;s=A.B"), ServerDataCells.of(Protocol.OPC_UA, "s=A.B", DataType.FP64HA));
        assertEquals("ns=2;i=10", ServerDataCells.canonical(Protocol.OPC_UA, "ns=02;i=0010"));
        assertEquals("ns=2;s=A", ServerDataCells.canonical(Protocol.OPC_UA, " ns=2;s=A "));
        org.junit.jupiter.api.Assertions.assertNotEquals(ServerDataCells.canonical(Protocol.OPC_UA, "ns=2;s=a"), ServerDataCells.canonical(Protocol.OPC_UA, "ns=2;s=A"));
        assertEquals("Tag1", ServerDataCells.canonical(Protocol.OPC_UA, "Tag1"));   // 읽을 수 없으면 그대로(검사가 따로 알린다)
    }

    @Test
    void xgtByteAddresses() {
        assertEquals(Arrays.asList("%DB20", "%DB21"), ServerDataCells.of(Protocol.XGT_PLC, "%dw10", DataType.UI16AB));
        assertEquals(Arrays.asList("%MB4", "%MB5", "%MB6", "%MB7"), ServerDataCells.of(Protocol.XGT_PLC, "%MD1", DataType.UI32AD));
        assertEquals(Collections.singletonList("%DB7"), ServerDataCells.of(Protocol.XGT_PLC, "%DB7", DataType.UI8));
    }

    /** 같은 번지를 3_000 과 3_0 두 이름으로 부르면 화면 깜빡임·lock·색인이 서로 다른 칸으로 본다. */
    @Test
    void leadingZerosAreDropped() {
        assertEquals("3_0", ServerDataCells.normalizeAddress(Protocol.MODBUS, "3_000"));
        assertEquals("3_71", ServerDataCells.normalizeAddress(Protocol.MODBUS, "03_071"));
        assertEquals("3_10", ServerDataCells.normalizeAddress(Protocol.MODBUS, "3_10"));
        assertEquals("%MW100", ServerDataCells.normalizeAddress(Protocol.XGT_PLC, "%MW0100"));
        assertEquals("%dw0", ServerDataCells.normalizeAddress(Protocol.XGT_PLC, "%dw000"));   // 대소문자는 그대로
        assertEquals("5", ServerDataCells.normalizeAddress(Protocol.OPC_AGENT, "005"));
        assertEquals("@RCUDI_1", ServerDataCells.normalizeAddress(Protocol.DAEYUN_RCU, "@RCUDI_01"));
        assertEquals("@RCUAI_12", ServerDataCells.normalizeAddress(Protocol.DAEYUN_RCU, "@RCUAI_012"));
        assertEquals("analog_input 1", ServerDataCells.normalizeAddress(Protocol.BACNET, "analog_input 0001"));
        assertEquals("1.3.6.1.4.1.0", ServerDataCells.normalizeAddress(Protocol.SNMP, "1.3.06.01.4.1.00"));
        assertEquals(".1.3.6.1", ServerDataCells.normalizeAddress(Protocol.SNMP, ".1.03.6.1"));
        assertEquals("1.3.6.1.4294967295", ServerDataCells.normalizeAddress(Protocol.SNMP, "1.3.6.1.04294967295"));
    }

    @Test
    void nonAddressTargetsAreLeftAlone() {
        assertEquals("x_y", ServerDataCells.normalizeAddress(Protocol.MODBUS, "x_y"));
        assertEquals("3_-01", ServerDataCells.normalizeAddress(Protocol.MODBUS, "3_-01"));
        assertEquals("%MWabc", ServerDataCells.normalizeAddress(Protocol.XGT_PLC, "%MWabc"));
        assertEquals("TEMP_01", ServerDataCells.normalizeAddress(Protocol.DAEYUN_RCU, "TEMP_01"));
        assertEquals("ch_007", ServerDataCells.normalizeAddress(Protocol.GENERIC, "ch_007"));
        assertEquals("arr[01]", ServerDataCells.normalizeAddress(Protocol.ETHERNET_IP, "arr[01]"));
        assertEquals("SELECT 01", ServerDataCells.normalizeAddress(Protocol.DB, "SELECT 01"));
    }

    @Test
    void canonicalUsesTheUnpaddedName() {
        assertEquals("3_0", ServerDataCells.canonical(Protocol.MODBUS, "3_000"));
        assertEquals("%MW100", ServerDataCells.canonical(Protocol.XGT_PLC, "%mw0100"));
        assertEquals(Collections.singletonList("3_0"), ServerDataCells.of(Protocol.MODBUS, "3_000", DataType.UI16AB));
        assertEquals(Arrays.asList("%MB200", "%MB201"), ServerDataCells.of(Protocol.XGT_PLC, "%MW0100", DataType.UI16AB));
    }

    @Test
    void ethernetIpTagsAndOthers() {
        assertEquals(Collections.singletonList("TAG1"), ServerDataCells.of(Protocol.ETHERNET_IP, "REAL@TAG1", DataType.FP32AD));
        assertEquals(Collections.singletonList("1.3.6.1.0"), ServerDataCells.of(Protocol.SNMP, "1.3.6.1.0", null));
        assertEquals(Collections.singletonList("@RCUAI_3"), ServerDataCells.of(Protocol.DAEYUN_RCU, "@RCUAI_3", null));
    }
}
