package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;

import java.util.Locale;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ubyte;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

/**
 * CTS DataType 과 OPC UA 노드 타입. 설계: docs/OPC_UA_SIMULATION_DESIGN.md §5·§5.1
 * <p>
 * OPC UA 바이너리 인코딩은 little-endian 이고 바이트 순서는 클라이언트에게 보이지 않는다. 그래서 타입은 폭·부호·실수만 본다.
 * 하위 장비(게이트웨이)의 바이트 순서는 하위 장비 쪽에서 풀고 여기에는 해석된 숫자만 온다.
 */
public final class OpcUaTypes {
    private OpcUaTypes() {
    }

    /** 노드의 OPC UA 기본 타입 */
    public enum Kind {
        DOUBLE(NodeIds.Double, -Double.MAX_VALUE, Double.MAX_VALUE),
        FLOAT(NodeIds.Float, -Float.MAX_VALUE, Float.MAX_VALUE),
        INT32(NodeIds.Int32, Integer.MIN_VALUE, Integer.MAX_VALUE),
        UINT32(NodeIds.UInt32, 0, 4294967295d),
        INT16(NodeIds.Int16, Short.MIN_VALUE, Short.MAX_VALUE),
        UINT16(NodeIds.UInt16, 0, 65535),
        SBYTE(NodeIds.SByte, Byte.MIN_VALUE, Byte.MAX_VALUE),
        BYTE(NodeIds.Byte, 0, 255),
        INT64(NodeIds.Int64, Long.MIN_VALUE, Long.MAX_VALUE),
        BOOLEAN(NodeIds.Boolean, 0, 1);

        public final NodeId dataTypeId;
        final double min;
        final double max;

        Kind(NodeId dataTypeId, double min, double max) {
            this.dataTypeId = dataTypeId;
            this.min = min;
            this.max = max;
        }

        /** 화면·로그용 OPC UA 타입 이름 */
        public String uaName() {
            switch (this) {
                case DOUBLE: return "Double";
                case FLOAT: return "Float";
                case INT32: return "Int32";
                case UINT32: return "UInt32";
                case INT16: return "Int16";
                case UINT16: return "UInt16";
                case SBYTE: return "SByte";
                case BYTE: return "Byte";
                case INT64: return "Int64";
                default: return "Boolean";
            }
        }
    }

    /**
     * 노드 타입. 자기 노드는 {@code OPC_UA} 의 표(§5), 하위 장비 노드는 그 장비 프로토콜의 data_type(§5.1)을 옮긴다.
     * 타입을 모르면 Double 이다.
     */
    public static Kind kindOf(DataType dataType, Protocol protocol, String target) {
        if (dataType == null) return Kind.DOUBLE;
        switch (dataType) {
            case BINARY: return Kind.BOOLEAN;
            case FLOAT: return Kind.DOUBLE;
            case INTEGER: return integerKind(protocol, target);
            case UI8: return Kind.BYTE;
            case SI8: return Kind.SBYTE;
            default:
                break;
        }
        String n = dataType.name();
        if (n.startsWith("UI16")) return Kind.UINT16;
        if (n.startsWith("SI16")) return Kind.INT16;
        if (n.startsWith("UI32")) return Kind.UINT32;
        if (n.startsWith("SI32")) return Kind.INT32;
        if (n.startsWith("SI64")) return Kind.INT64;
        if (n.startsWith("FP32")) return Kind.FLOAT;
        return Kind.DOUBLE;
    }

    /** 폭 없는 INTEGER 를 담는 가장 작은 타입. ServerDataValueRules.integerRange 와 짝이다 */
    private static Kind integerKind(Protocol protocol, String target) {
        String t = target == null ? "" : target;
        if (protocol == Protocol.SNMP) return Kind.INT32;
        if (protocol == Protocol.BACNET && t.toLowerCase(Locale.ROOT).startsWith("multi_state_")) return Kind.UINT32;
        if (protocol == Protocol.DAEYUN_RCU && t.startsWith("@RCUAI_")) return Kind.INT16;
        return Kind.INT64;
    }

    /** 저장된 숫자를 노드 타입의 Variant 로. 범위를 넘으면 끝 값에 붙인다(정상 경로에서는 쓰기 검사가 먼저 막는다) */
    public static Variant toVariant(Kind kind, double value) {
        if (Double.isNaN(value)) value = 0;
        double v = kind == Kind.DOUBLE || kind == Kind.FLOAT ? value : Math.rint(value);
        v = Math.max(kind.min, Math.min(kind.max, v));
        switch (kind) {
            case DOUBLE: return Variant.ofDouble(v);
            case FLOAT: return Variant.ofFloat((float) v);
            case INT32: return Variant.ofInt32((int) v);
            case UINT32: return Variant.ofUInt32(uint((long) v));
            case INT16: return Variant.ofInt16((short) v);
            case UINT16: return Variant.ofUInt16(ushort((int) v));
            case SBYTE: return Variant.ofSByte((byte) v);
            case BYTE: return Variant.ofByte(ubyte((int) v));
            case INT64: return Variant.ofInt64((long) v);
            default: return Variant.ofBoolean(v != 0);
        }
    }

    /**
     * 클라이언트가 쓴 값을 숫자로. 타입이 노드와 같은지는 Milo 가 먼저 본다(§6.3). 숫자도 Boolean 도 아니면 null.
     */
    public static Double fromVariant(Object value) {
        if (value instanceof Boolean) return ((Boolean) value) ? 1d : 0d;
        if (value instanceof Number) return ((Number) value).doubleValue();
        return null;
    }
}
