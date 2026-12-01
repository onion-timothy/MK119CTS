package com.onionsoftware.mk119.commtestsuite.io.netty.packet.bacnet;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.io.bacnet.tag.BACnetUnsignedInteger;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static com.onionsoftware.mk119.commtestsuite.io.bacnet.BACnetConstants.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * I-Am 인코딩(docs/BACNET_PERIODIC_IAM_DESIGN.md §3.3)과 I-Am 수신 판별(§4).
 * NPDU 는 로컬 장비 모양(SNET·SADR 없음)이다 — docs/BACNET_DEVICE_ENDPOINT_DESIGN.md §4.
 */
class BACnetIAmTest {

    /** 인스턴스 7, Who-Is 응답(0x0a) */
    private static final String IAM_7_UNICAST =
            "810a0015"                       // BVLC: Annex J, Original-Unicast, 길이 21
            + "0100"                         // NPDU: v1, control 0x00 (로컬 장비)
            + "1000"                         // Unconfirmed-Request, I-Am
            + "c402000007"                   // device,7
            + "2205c4"                       // Max APDU 1476
            + "9100"                         // segmented-both
            + "220278";                      // Vendor 632

    private static String hex(ByteBuf b) {
        try { return ByteBufUtil.hexDump(b); } finally { b.release(); }
    }

    @Test
    void whoIsResponseBytes() {
        assertEquals(IAM_7_UNICAST, hex(BACnetIAm.encode(7, BACNET_BVLC_FUNCTION_ORIGINAL_UNICAST_NPDU)));
    }

    @Test
    void periodicDiffersOnlyInBvlcFunction() {
        String broadcast = hex(BACnetIAm.encode(7, BACNET_BVLC_FUNCTION_ORIGINAL_BROADCAST_NPDU));
        assertEquals("810b" + IAM_7_UNICAST.substring(4), broadcast);
    }

    @Test
    void largeInstanceInDeviceIdentifier() {
        // Device Identifier 는 22비트 인스턴스를 그대로 담는다. NPDU 에 인스턴스를 넣지 않으므로 255 를 넘어도 겹치지 않는다
        String h = hex(BACnetIAm.encode(65536, BACNET_BVLC_FUNCTION_ORIGINAL_BROADCAST_NPDU));
        assertTrue(h.contains("c402010000"), h);
        assertTrue(h.startsWith("810b00150100"), h);
    }

    // ── Who-Is 응답 ────────────────────────────────────────

    private static Device device(int instance) {
        Device d = new Device();
        Map<Object, Object> cs = new HashMap<>();
        cs.put("deviceInstanceId", String.valueOf(instance));
        d.setCommunicationSettings(cs);
        return d;
    }

    private static BACnetWhois whois(long low, long high) {
        BACnetWhois w = new BACnetWhois(new BACnetPacket());
        w.setDeviceInstanceRangeLowLimit(new BACnetUnsignedInteger(low));
        w.setDeviceInstanceRangeHighLimit(new BACnetUnsignedInteger(high));
        return w;
    }

    @Test
    void whoIsWithoutRangeAnswers() {
        assertEquals(IAM_7_UNICAST, hex(whois(-1, -1).encodeBACnetIAmDeviceResponse(device(7))));
    }

    @Test
    void whoIsRangeIncludesBothEnds() {
        assertNotNull(whois(7, 7).encodeBACnetIAmDeviceResponse(device(7)));
        assertNotNull(whois(0, 4194303).encodeBACnetIAmDeviceResponse(device(7)));
        assertNull(whois(8, 10).encodeBACnetIAmDeviceResponse(device(7)));
        assertNull(whois(1, 6).encodeBACnetIAmDeviceResponse(device(7)));
    }

    // ── I-Am 판별 ──────────────────────────────────────────

    private static ByteBuf bytes(String hex) {
        return Unpooled.wrappedBuffer(ByteBufUtil.decodeHexDump(hex));
    }

    @Test
    void detectsOwnIAmWithoutMovingReader() {
        ByteBuf b = bytes(IAM_7_UNICAST);
        assertTrue(BACnetIAm.isIAm(b));
        assertEquals(0, b.readerIndex());
    }

    @Test
    void detectsIAmWithoutNpduAddresses() {
        // 실물 장비가 흔히 보내는 모양: NPDU control 0x00
        assertTrue(BACnetIAm.isIAm(bytes("810b001401001000c402000007" + "2205c4" + "9103" + "220278".substring(0, 4))));
    }

    @Test
    void detectsIAmWithSourceAddress() {
        // 예전 CTS 처럼 SNET 2·SADR 6바이트를 넣은 I-Am 도 I-Am 이다
        assertTrue(BACnetIAm.isIAm(bytes("810b001e" + "0108000206000000000007" + "1000c402000007" + "2205c4" + "9100" + "220278")));
    }

    @Test
    void detectsIAmWithDestinationAndHop() {
        // control 0x20: DNET ffff, DLEN 0, hop ff
        assertTrue(BACnetIAm.isIAm(bytes("810b0018" + "0120ffff00ff" + "1000c402000007")));
    }

    @Test
    void whoIsAndReadPropertyAreNotIAm() {
        assertFalse(BACnetIAm.isIAm(bytes("810b000801001008")));                    // Who-Is
        assertFalse(BACnetIAm.isIAm(bytes("810a00110120000201070100000c0c00000001195500".substring(0, 30)))); // Confirmed
        assertFalse(BACnetIAm.isIAm(bytes("810a0006")));                            // 짧음
        assertFalse(BACnetIAm.isIAm(bytes("0000000000000000")));                    // BVLC 아님
        assertFalse(BACnetIAm.isIAm(bytes("810b00070180" + "00")));                 // 네트워크 계층 메시지
    }
}
