package com.onionsoftware.mk119.commtestsuite.io.netty.packet.bacnet;

import com.onionsoftware.mk119.commtestsuite.io.bacnet.tag.BACnetEnumerated;
import com.onionsoftware.mk119.commtestsuite.io.bacnet.tag.BACnetObjectIdentifier;
import com.onionsoftware.mk119.commtestsuite.io.bacnet.tag.BACnetUnsignedInteger;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import static com.onionsoftware.mk119.commtestsuite.io.bacnet.BACnetConstants.*;
import static com.onionsoftware.mk119.commtestsuite.io.netty.tool.BACnetByteBufUtils.*;

/**
 * I-Am 패킷 인코딩. Who-Is 응답과 주기 I-Am 이 같이 쓴다(docs/BACNET_PERIODIC_IAM_DESIGN.md §3.3).
 * <p>
 * 두 경우는 BVLC 함수만 다르다. NPDU 는 로컬 장비(SNET·SADR 없음)로 같다. 클라이언트는 어느 길로 알게 되든
 * 장비를 I-Am 을 보낸 IP:포트로 등록한다(docs/BACNET_DEVICE_ENDPOINT_DESIGN.md §4).
 */
public final class BACnetIAm {

    private BACnetIAm() {}

    /**
     * @param deviceInstance 장비 인스턴스(설정의 deviceInstanceId)
     * @param bvlcFunction   {@link com.onionsoftware.mk119.commtestsuite.io.bacnet.BACnetConstants#BACNET_BVLC_FUNCTION_ORIGINAL_UNICAST_NPDU}
     *                       (Who-Is 응답) 또는 {@code ..._ORIGINAL_BROADCAST_NPDU}(주기 I-Am)
     */
    public static ByteBuf encode(int deviceInstance, byte bvlcFunction) {
        ByteBuf buf = Unpooled.buffer();
        ByteBuf bvlc = Unpooled.buffer();
        ByteBuf npdu = Unpooled.buffer();
        ByteBuf apdu = Unpooled.buffer();

        bvlc.writeByte(BACNET_BVLC_TYPE_BACNET_IP_ANNEX_J);
        bvlc.writeByte(bvlcFunction);
        writeBACnetNPDU(npdu);

        apdu.writeByte(BACNET_APDU_TYPE_UNCONFIRMED_REQ << 4);
        apdu.writeByte(BACNET_APDU_SERVICE_I_AM);

        // I-Am Device Identifier (4바이트)
        BACnetObjectIdentifier oid = new BACnetObjectIdentifier(BACNET_OBJECT_TYPE_device, deviceInstance);
        oid.setTagClass(BACNET_TAG_CLASS_APPLICATION);
        oid.setTagNumber(BACNET_APPLICATION_TAG_NUMBER_OBJECT_IDENTIFIER);
        oid.setLength((byte) 0x04);
        writeBACnetTag(apdu, oid);

        // Max APDU Length Accepted (1476)
        BACnetUnsignedInteger maxApdu = new BACnetUnsignedInteger(1476);
        maxApdu.setTagClass(BACNET_TAG_CLASS_APPLICATION);
        maxApdu.setTagNumber(BACNET_APPLICATION_TAG_NUMBER_UNSIGNED_INTEGER);
        maxApdu.setLength((byte) 0x02);
        writeBACnetTag(apdu, maxApdu);

        // Segmentation Supported (0 = segmented-both)
        BACnetEnumerated segmentation = new BACnetEnumerated(0);
        segmentation.setTagClass(BACNET_TAG_CLASS_APPLICATION);
        segmentation.setTagNumber(BACNET_APPLICATION_TAG_NUMBER_ENUMERATED);
        segmentation.setLength((byte) 0x01);
        writeBACnetTag(apdu, segmentation);

        // Vendor ID
        BACnetUnsignedInteger vendorId = new BACnetUnsignedInteger(0x0278);
        vendorId.setTagClass(BACNET_TAG_CLASS_APPLICATION);
        vendorId.setTagNumber(BACNET_APPLICATION_TAG_NUMBER_UNSIGNED_INTEGER);
        vendorId.setLength((byte) 0x02);
        writeBACnetTag(apdu, vendorId);

        mergeBACnetBuffers(buf, bvlc, npdu, apdu);
        bvlc.release();
        npdu.release();
        apdu.release();
        return buf;
    }

    /**
     * 받은 UDP 내용이 I-Am 인지 본다. readerIndex 를 옮기지 않는다(getByte 만 쓴다).
     * BVLC(4) → NPDU(version, control, DNET/DLEN/DADR, SNET/SLEN/SADR, hop) → APDU 첫 두 바이트.
     * 모양이 맞지 않거나 짧으면 false 다 — 원래 디코딩에 맡긴다.
     */
    public static boolean isIAm(ByteBuf in) {
        int i = in.readerIndex();
        int end = in.writerIndex();
        if (end - i < 6 || in.getByte(i) != BACNET_BVLC_TYPE_BACNET_IP_ANNEX_J) return false;
        int p = i + 4;                            // BVLC 건너뜀
        if (in.getByte(p) != BACNET_NPDU_VERSION_ASHRAE_135_1995) return false;
        int control = in.getByte(p + 1) & 0xFF;
        if ((control & BACNET_NPDU_CONTROL_NET_MSG) != 0) return false;
        p += 2;
        boolean dest = (control & BACNET_NPDU_CONTROL_DEST_PRESENT) != 0;
        if (dest) {
            if (p + 3 > end) return false;
            p += 3 + (in.getByte(p + 2) & 0xFF);  // DNET(2) DLEN(1) DADR
        }
        if ((control & BACNET_NPDU_CONTROL_SRC_PRESENT) != 0) {
            if (p + 3 > end) return false;
            p += 3 + (in.getByte(p + 2) & 0xFF);  // SNET(2) SLEN(1) SADR
        }
        if (dest) p += 1;                         // hop count
        if (p + 2 > end) return false;
        return ((in.getByte(p) >> 4) & 0x0F) == BACNET_APDU_TYPE_UNCONFIRMED_REQ
                && in.getByte(p + 1) == BACNET_APDU_SERVICE_I_AM;
    }
}
