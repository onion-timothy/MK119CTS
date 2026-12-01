package com.onionsoftware.mk119.commtestsuite.io.netty.packet.bacnet;


import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.io.bacnet.tag.BACnetUnsignedInteger;
import io.netty.buffer.ByteBuf;
import lombok.Getter;
import lombok.Setter;

import static com.onionsoftware.mk119.commtestsuite.io.bacnet.BACnetConstants.*;

@Getter
@Setter
public class BACnetWhois extends BACnetPacket {
    BACnetUnsignedInteger deviceInstanceRangeLowLimit = new BACnetUnsignedInteger(-1);
    BACnetUnsignedInteger deviceInstanceRangeHighLimit = new BACnetUnsignedInteger(-1);

    public BACnetWhois(BACnetPacket packet) {
        this.setBvlc_type(packet.getBvlc_type());
        this.setBvlc_func(packet.getBvlc_func());
        this.setBvlc_len(packet.getBvlc_len());
        this.setBacnetNPDU(packet.getBacnetNPDU());
        this.setBacnetAPDU(packet.getBacnetAPDU());
    }

    /**
     * 이 Who-Is 에 응답할 I-Am. 범위 밖이면 null.
     * 범위(low·high)는 규격대로 양 끝을 포함한다. 범위가 없으면 모든 장비가 응답한다.
     */
    public ByteBuf encodeBACnetIAmDeviceResponse(Device device) {
        int deviceInstanceNumber = Integer.parseInt(device.getCommunicationSettings().get("deviceInstanceId").toString());
        long low = this.getDeviceInstanceRangeLowLimit().getValue();
        long high = this.getDeviceInstanceRangeHighLimit().getValue();
        boolean unbounded = low == -1 && high == -1;
        if (unbounded || (deviceInstanceNumber >= low && deviceInstanceNumber <= high)) {
            return BACnetIAm.encode(deviceInstanceNumber, BACNET_BVLC_FUNCTION_ORIGINAL_UNICAST_NPDU);
        }
        return null;
    }
}
