package com.onionsoftware.mk119.commtestsuite.io.netty.serverData;

import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.io.netty.tool.ByteBufUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import java.util.EnumMap;
import java.util.Map;

/**
 * 레지스터·바이트 블록에 펼쳐 둔 값을 다시 숫자로 읽는다. {@link ByteBufUtils#writeData} 의 역방향이다.
 * <p>
 * 바이트 순서는 타입 이름(AD, CB, BC, DA …)에서 짐작하지 않고, 쓰는 함수에 바이트가 모두 다른 값을 한 번 써 보아 정한다.
 * 그래서 쓰는 쪽이 어떤 순서로 쓰든 "써서 다시 읽으면 같은 값" 이 된다(docs/OPC_UA_SIMULATION_DESIGN.md §6.5).
 */
final class TypedBytes {
    private TypedBytes() {
    }

    /** 타입 → 저장 순서의 i 번째 바이트가 big-endian 표현의 몇 번째 바이트인지 */
    private static final Map<DataType, int[]> ORDER = new EnumMap<>(DataType.class);

    static synchronized int[] order(DataType type) {
        return ORDER.computeIfAbsent(type, TypedBytes::probe);
    }

    /** big-endian 바이트가 모두 다른 값을 써서 저장 순서를 알아낸다 */
    private static int[] probe(DataType type) {
        int n = type.getByteCount();
        byte[] be = new byte[n];
        // 바이트가 모두 다른 값. 64비트 정수는 값이 double 을 거쳐 쓰이므로 2^53 안에 들게 맨 앞을 00·1E 로 둔다
        boolean wideInteger = n == 8 && !type.name().startsWith("FP");
        for (int i = 0; i < n; i++) be[i] = wideInteger ? (byte) (i == 0 ? 0 : 0x0F * (i + 1)) : (byte) (0x31 + i * 0x11);
        double probe = valueOf(type, be);
        ByteBuf buf = Unpooled.buffer();
        try {
            ByteBufUtils.writeData(buf, type, probe);
            byte[] stored = new byte[buf.readableBytes()];
            buf.readBytes(stored);
            int[] order = new int[stored.length];
            for (int i = 0; i < stored.length; i++) {
                order[i] = -1;
                for (int k = 0; k < n; k++) if (be[k] == stored[i]) order[i] = k;
                if (order[i] < 0) throw new IllegalStateException("cannot map byte order of " + type);
            }
            return order;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("no writer for " + type, e);
        } finally {
            buf.release();
        }
    }

    /** 저장된 바이트(쓰인 순서)를 그 타입의 숫자로 */
    static double decode(DataType type, byte[] stored) {
        int[] order = order(type);
        byte[] be = new byte[order.length];
        for (int i = 0; i < order.length; i++) be[order[i]] = stored[i];
        return valueOf(type, be);
    }

    /** big-endian 바이트를 그 타입의 숫자로. 8비트 이하 정수의 바이트는 64비트 안에 들어가도록 프로브 값을 고른다 */
    private static double valueOf(DataType type, byte[] be) {
        long bits = 0;
        for (byte b : be) bits = (bits << 8) | (b & 0xFF);
        String n = type.name();
        int width = be.length * 8;
        if (n.startsWith("FP32")) return Float.intBitsToFloat((int) bits);
        if (n.startsWith("FP64")) return Double.longBitsToDouble(bits);
        if (n.startsWith("UI")) return width == 64 ? (double) bits : bits;   // UI64 는 없다
        // 부호 있는 정수: 폭에 맞춰 부호를 늘린다
        long signed = width == 64 ? bits : (bits << (64 - width)) >> (64 - width);
        return signed;
    }
}
