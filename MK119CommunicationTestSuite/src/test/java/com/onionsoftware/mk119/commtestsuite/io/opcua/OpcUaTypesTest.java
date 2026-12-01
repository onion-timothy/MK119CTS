package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UByte;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.junit.jupiter.api.Test;

import static com.onionsoftware.mk119.commtestsuite.io.opcua.OpcUaTypes.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** CTS DataType ↔ OPC UA 타입(docs/OPC_UA_SIMULATION_DESIGN.md §5·§5.1) */
class OpcUaTypesTest {

    private static OpcUaTypes.Kind kind(DataType t) {
        return OpcUaTypes.kindOf(t, Protocol.OPC_UA, "ns=2;s=A");
    }

    @Test
    void ownNodeTable() {
        assertEquals(DOUBLE, kind(DataType.FP64HA));
        assertEquals(FLOAT, kind(DataType.FP32DA));
        assertEquals(INT32, kind(DataType.SI32DA));
        assertEquals(UINT32, kind(DataType.UI32DA));
        assertEquals(INT16, kind(DataType.SI16BA));
        assertEquals(UINT16, kind(DataType.UI16BA));
        assertEquals(SBYTE, kind(DataType.SI8));
        assertEquals(BYTE, kind(DataType.UI8));
        assertEquals(INT64, kind(DataType.SI64HA));
        assertEquals(BOOLEAN, kind(DataType.BINARY));
        assertEquals(DOUBLE, kind(null), "타입을 모르면 Double");
    }

    @Test
    void memberNodesIgnoreByteOrder() {
        assertEquals(UINT32, OpcUaTypes.kindOf(DataType.UI32CB, Protocol.MODBUS, "3_0"));
        assertEquals(FLOAT, OpcUaTypes.kindOf(DataType.FP32BC, Protocol.MODBUS, "3_0"));
        assertEquals(INT16, OpcUaTypes.kindOf(DataType.SI16AB, Protocol.XGT_PLC, "%MW0"));
        assertEquals(DOUBLE, OpcUaTypes.kindOf(DataType.FLOAT, Protocol.SNMP, "1.3.6.1"));
    }

    @Test
    void integerTakesTheSmallestTypeThatHoldsItsRange() {
        assertEquals(INT32, OpcUaTypes.kindOf(DataType.INTEGER, Protocol.SNMP, "1.3.6.1"));
        assertEquals(UINT32, OpcUaTypes.kindOf(DataType.INTEGER, Protocol.BACNET, "multi_state_value 1"));
        assertEquals(INT16, OpcUaTypes.kindOf(DataType.INTEGER, Protocol.DAEYUN_RCU, "@RCUAI_1"));
        assertEquals(INT64, OpcUaTypes.kindOf(DataType.INTEGER, Protocol.GENERIC, "x"));
    }

    @Test
    void variantsCarryTheNodeTypeAndClampAtTheEdges() {
        assertEquals(1.5, OpcUaTypes.toVariant(DOUBLE, 1.5).value());
        assertEquals(1.5f, OpcUaTypes.toVariant(FLOAT, 1.5).value());
        assertEquals(UInteger.valueOf(4294967295L), OpcUaTypes.toVariant(UINT32, 4294967295d).value());
        assertEquals(UShort.valueOf(65535), OpcUaTypes.toVariant(UINT16, 70000).value());
        assertEquals((short) -32768, OpcUaTypes.toVariant(INT16, -40000).value());
        assertEquals(UByte.valueOf(0), OpcUaTypes.toVariant(BYTE, -1).value());
        assertEquals((byte) -128, OpcUaTypes.toVariant(SBYTE, -128).value());
        assertEquals(Long.MAX_VALUE, OpcUaTypes.toVariant(INT64, 1e30).value());
        assertEquals(Boolean.TRUE, OpcUaTypes.toVariant(BOOLEAN, 1).value());
        assertEquals(Boolean.FALSE, OpcUaTypes.toVariant(BOOLEAN, 0).value());
        assertEquals(7, OpcUaTypes.toVariant(INT32, 6.6).value(), "정수 노드는 반올림");
    }

    @Test
    void writtenValuesBecomeNumbers() {
        assertEquals(1.0, OpcUaTypes.fromVariant(Boolean.TRUE));
        assertEquals(65535.0, OpcUaTypes.fromVariant(UShort.valueOf(65535)));
        assertEquals(-3.0, OpcUaTypes.fromVariant((short) -3));
        assertNull(OpcUaTypes.fromVariant("text"));
    }
}
