package com.onionsoftware.mk119.commtestsuite.io.netty.serverData;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * readTyped 왕복: setServerData 로 쓴 값을 readTyped 가 그대로 읽는다(docs/OPC_UA_SIMULATION_DESIGN.md §6.5·§12.1).
 * Modbus·XGT 의 모든 폭·바이트 순서와 경계값.
 */
class ServerDataReadTypedTest {

    private static double[] samples(DataType t) {
        String n = t.name();
        if (n.startsWith("FP32")) return new double[]{0, 1.5, -2.25, 3.4028234663852886E38, -1.0E-30};
        if (n.startsWith("FP64")) return new double[]{0, 1.5, -2.25, Double.MAX_VALUE, -4.9E-324, 123456.789};
        if (n.startsWith("UI16")) return new double[]{0, 1, 65535, 32768};
        if (n.startsWith("SI16")) return new double[]{0, -1, 32767, -32768};
        if (n.startsWith("UI32")) return new double[]{0, 1, 4294967295d, 2147483648d};
        if (n.startsWith("SI32")) return new double[]{0, -1, 2147483647, -2147483648};
        if (n.startsWith("SI64")) return new double[]{0, -1, 9007199254740992d, -9007199254740992d, 123456789012345d};
        if (n.equals("UI8")) return new double[]{0, 255, 128};
        if (n.equals("SI8")) return new double[]{0, -128, 127};
        return new double[0];
    }

    @Test
    void modbusRegistersRoundTripEveryTypeAndByteOrder() throws Exception {
        ModbusData m = new ModbusData(100);
        int checked = 0;
        for (DataType t : DataTypeRules.allowed(Protocol.MODBUS, "3_0")) {
            for (String fc : new String[]{"3_", "4_"}) {
                for (double v : samples(t)) {
                    assertTrue(m.setServerData(fc + "10", v, t, ServerDataChangeSource.API_WRITE, 0));
                    Double back = m.readTyped(fc + "10", t);
                    assertNotNull(back, t + " " + fc);
                    assertEquals(t.name().startsWith("FP32") ? (double) (float) v : v, back, 0.0, t + " " + fc + " " + v);
                    checked++;
                }
            }
        }
        assertTrue(checked > 100, "모든 레지스터 타입: " + checked);
    }

    @Test
    void modbusBitsAndUntypedRegisters() throws Exception {
        ModbusData m = new ModbusData(10);
        m.setServerData("1_3", 1, DataType.BINARY, ServerDataChangeSource.API_WRITE, 0);
        assertEquals(1.0, m.readTyped("1_3", DataType.BINARY));
        assertEquals(0.0, m.readTyped("2_3", DataType.BINARY));
        m.setServerData("3_0", 65535, DataType.UI16AB, ServerDataChangeSource.API_WRITE, 0);
        assertEquals(65535.0, m.readTyped("3_0", null), "타입이 없으면 레지스터 원시 값");
        assertNull(m.readTyped("3_9", DataType.UI32AD), "범위를 넘으면 null");
    }

    @Test
    void xgtBlocksRoundTripEveryTypeAndByteOrder() throws Exception {
        XGTData x = new XGTData(1000);
        int checked = 0;
        for (String size : new String[]{"B", "W", "D"}) {
            String target = "%D" + size + "4";
            for (DataType t : DataTypeRules.allowed(Protocol.XGT_PLC, target)) {
                for (double v : samples(t)) {
                    assertTrue(x.setServerData(target, v, t, ServerDataChangeSource.API_WRITE, 0));
                    Double back = x.readTyped(target, t);
                    assertEquals(t.name().startsWith("FP32") ? (double) (float) v : v, back, 0.0, target + " " + t + " " + v);
                    checked++;
                }
            }
        }
        assertTrue(checked > 40, "모든 XGT 타입: " + checked);
    }

    @Test
    void plainProtocolsReadTheValue() throws Exception {
        SnmpData s = new SnmpData();
        s.setServerData("1.3.6.1.4.1.1.0", 42, DataType.INTEGER, ServerDataChangeSource.API_WRITE, 0);
        assertEquals(42.0, s.readTyped("1.3.6.1.4.1.1.0", DataType.INTEGER));
        assertNull(s.readTyped("1.3.6.1.9", DataType.INTEGER));
    }

    @Test
    void writabilityFollowsTheProtocolHandlers() {
        Device mb = device(Protocol.MODBUS);
        assertTrue(ProtocolWritability.isClientWritable(mb, "1_0"));
        assertTrue(ProtocolWritability.isClientWritable(mb, "3_0"));
        assertFalse(ProtocolWritability.isClientWritable(mb, "2_0"));
        assertFalse(ProtocolWritability.isClientWritable(mb, "4_0"));
        assertTrue(ProtocolWritability.isClientWritable(device(Protocol.XGT_PLC), "%MW0"));
        assertTrue(ProtocolWritability.isClientWritable(device(Protocol.SNMP), "1.3.6.1"));
        assertTrue(ProtocolWritability.isClientWritable(device(Protocol.BACNET), "analog_value 1"));
        assertTrue(ProtocolWritability.isClientWritable(device(Protocol.ETHERNET_IP), "TAG1"));
        assertFalse(ProtocolWritability.isClientWritable(device(Protocol.OPC_AGENT), "0"));
        assertFalse(ProtocolWritability.isClientWritable(device(Protocol.DAEYUN_RCU), "@RCUAI_1"));
        assertFalse(ProtocolWritability.isClientWritable(device(Protocol.DAEYUN_RCU), "@RCUDI_1"));
        assertFalse(ProtocolWritability.isClientWritable(device(Protocol.GENERIC), "x"), "정의를 볼 수 없으면 읽기 전용");
    }

    private static Device device(Protocol p) {
        Device d = new Device();
        d.setProtocol(p);
        return d;
    }
}
