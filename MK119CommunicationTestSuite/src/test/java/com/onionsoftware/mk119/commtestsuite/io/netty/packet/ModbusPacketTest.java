package com.onionsoftware.mk119.commtestsuite.io.netty.packet;

import com.onionsoftware.mk119.commtestsuite.io.netty.tool.ByteBufUtils;
import com.onionsoftware.mk119.commtestsuite.io.netty.tool.Checksum;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/** Modbus 요청 해석. FC16(Write Multiple Registers)의 TCP·RTU 프레임 */
class ModbusPacketTest {

    /** uid 1, FC16, 시작 10, 레지스터 2개, 값 0x4148 0x0000(FLOAT 12.5) */
    private static final byte[] FC16_PDU = {
            0x01, 0x10, 0x00, 0x0A, 0x00, 0x02, 0x04, 0x41, 0x48, 0x00, 0x00};

    private static ByteBuf tcp(byte[] pdu) {
        ByteBuf b = Unpooled.buffer();
        b.writeShort(7).writeShort(0).writeShort(pdu.length).writeBytes(pdu);
        return b;
    }

    private static ByteBuf rtu(byte[] pdu) {
        ByteBuf b = Unpooled.buffer();
        b.writeBytes(pdu).writeShort(Checksum.getCRC16(pdu));
        return b;
    }

    @Test
    void tcpWriteMultipleKeepsQuantityAndValues() {
        Modbus m = ByteBufUtils.parseModbusPacket(tcp(FC16_PDU), 1, Modbus.MODBUS_TCP);
        assertNotNull(m);
        assertEquals(Modbus.FC_16, m.getFc());
        assertEquals(10, m.getRegister());
        assertEquals(2, m.getRequestSize());
        assertArrayEquals(new byte[]{0x41, 0x48, 0x00, 0x00}, m.getParamter());
    }

    @Test
    void rtuWriteMultipleChecksCrcOverWholeFrame() {
        Modbus m = ByteBufUtils.parseModbusPacket(rtu(FC16_PDU), 1, Modbus.MODBUS_RTU);
        assertNotNull(m, "CRC 는 데이터까지 포함한 프레임 전체에 건다");
        assertEquals(10, m.getRegister());
        assertEquals(2, m.getRequestSize());
        assertArrayEquals(new byte[]{0x41, 0x48, 0x00, 0x00}, m.getParamter());

        ByteBuf broken = rtu(FC16_PDU);
        broken.setByte(8, 0x49);   // 값을 바꾸면 CRC 가 맞지 않는다
        assertNull(ByteBufUtils.parseModbusPacket(broken, 1, Modbus.MODBUS_RTU));
    }

    @Test
    void rtuReadStillWorks() {
        byte[] pdu = {0x01, 0x03, (byte) 0x9C, 0x40, 0x00, 0x02};   // 레지스터 40000 은 부호 없는 수로 읽는다
        Modbus m = ByteBufUtils.parseModbusPacket(rtu(pdu), 1, Modbus.MODBUS_RTU);
        assertNotNull(m);
        assertEquals(40000, m.getRegister());
        assertEquals(2, m.getRequestSize());
    }

    @Test
    void marksBadQuantityOrByteCountAsIllegalValue() {
        Modbus ok = ByteBufUtils.parseModbusPacket(tcp(FC16_PDU), 1, Modbus.MODBUS_TCP);
        assertEquals(0, ok.getException());

        byte[] badCount = {0x01, 0x10, 0x00, 0x0A, 0x00, 0x02, 0x03, 0x00, 0x01, 0x02};   // 2개에 3바이트
        Modbus m = ByteBufUtils.parseModbusPacket(tcp(badCount), 1, Modbus.MODBUS_TCP);
        assertNotNull(m, "예외 03 으로 응답해야 하므로 버리지 않는다");
        assertEquals(Modbus.EXCEPTION_ILLEGAL_DATA_VALUE, m.getException());
        m = ByteBufUtils.parseModbusPacket(rtu(badCount), 1, Modbus.MODBUS_RTU);
        assertNotNull(m, "RTU 도 byte count 만큼 읽고 CRC 를 맞춘다");
        assertEquals(Modbus.EXCEPTION_ILLEGAL_DATA_VALUE, m.getException());

        byte[] zero = {0x01, 0x10, 0x00, 0x0A, 0x00, 0x00, 0x00};
        assertEquals(Modbus.EXCEPTION_ILLEGAL_DATA_VALUE, ByteBufUtils.parseModbusPacket(tcp(zero), 1, Modbus.MODBUS_TCP).getException());
    }

    @Test
    void dropsTruncatedFrames() {
        byte[] truncated = Arrays.copyOf(FC16_PDU, 9);   // 값 4바이트 중 2바이트만
        assertNull(ByteBufUtils.parseModbusPacket(tcp(truncated), 1, Modbus.MODBUS_TCP));
        assertNull(ByteBufUtils.parseModbusPacket(rtu(truncated), 1, Modbus.MODBUS_RTU));
    }

    @Test
    void marksUnsupportedFunctionAsIllegalFunction() {
        byte[] fc15 = {0x01, 0x0F, 0x00, 0x00, 0x00, 0x08, 0x01, (byte) 0xFF};
        Modbus m = ByteBufUtils.parseModbusPacket(tcp(fc15), 1, Modbus.MODBUS_TCP);
        assertNotNull(m);
        assertEquals(0x0F, m.getFc());
        assertEquals(Modbus.EXCEPTION_ILLEGAL_FUNCTION, m.getException());

        m = ByteBufUtils.parseModbusPacket(rtu(fc15), 1, Modbus.MODBUS_RTU);
        assertNotNull(m, "모양을 모르는 FC 는 받은 것 전부를 한 프레임으로 보고 CRC 를 맞춘다");
        assertEquals(Modbus.EXCEPTION_ILLEGAL_FUNCTION, m.getException());

        ByteBuf broken = rtu(fc15);
        broken.setByte(3, 0x7F);
        assertNull(ByteBufUtils.parseModbusPacket(broken, 1, Modbus.MODBUS_RTU), "CRC 가 틀리면 응답하지 않는다");
    }
}
