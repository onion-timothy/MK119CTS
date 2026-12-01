package com.onionsoftware.mk119.commtestsuite.io.netty.handler;


import org.slf4j.LoggerFactory;
import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.io.bacnet.BACnetService;
import com.onionsoftware.mk119.commtestsuite.io.bacnet.tag.BACnetObjectIdentifier;
import com.onionsoftware.mk119.commtestsuite.io.bacnet.tag.BACnetUnsignedInteger;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServer;
import com.onionsoftware.mk119.commtestsuite.io.netty.packet.bacnet.*;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.BACnetData;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataChangeSource;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.concurrent.ScheduledFuture;
import com.onionsoftware.mk119.commtestsuite.io.netty.tool.ByteBufUtils;
import java.net.InetSocketAddress;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static com.onionsoftware.mk119.commtestsuite.io.bacnet.BACnetConstants.*;

public class BACnetHandler extends MkHandler {
    private final BACnetService bacnetService;
    private final SimulationService simulationService;

    public BACnetHandler(IOServer server, BACnetService bacnetService, SimulationService simulationService) {
        super(server);
        this.bacnetService = bacnetService;
        this.simulationService = simulationService;
    }

    // ── 주기 I-Am (docs/BACNET_PERIODIC_IAM_DESIGN.md §3) ─────────
    // 모두 이 채널의 이벤트 루프에서만 만진다. 그래서 동기화가 필요 없다.

    /** 걸어 둔 주기 작업. 꺼져 있으면 null */
    private ScheduledFuture<?> iAmTask;
    /** 마지막 전송이 실패했는지. 경고를 한 번만 남기고 다시 성공하면 알리려고 쥔다 */
    private boolean iAmFailing;

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        super.channelActive(ctx);
        int interval = iAmIntervalSeconds();
        if (interval <= 0) return;

        Device device = getTarget().getDevice();
        Object broadcast = device.getCommunicationSettings().get("broadcast");
        // 주소는 여기서 한 번만 푼다. 이름이면 DNS 를 타는데, 주기마다 이벤트 루프에서 기다리지 않게 한다.
        // 설정을 바꾸면 장비가 다시 뜨므로 그때 다시 푼다.
        InetSocketAddress dest = new InetSocketAddress(broadcast == null ? "" : broadcast.toString().trim(), 0xbac0);
        if (dest.isUnresolved()) {
            LoggerFactory.getLogger("io").warn("BACnet I-Am is off for device {}({}): broadcast address \"{}\" does not resolve.",
                    device.getName(), device.getId(), broadcast);
            return;
        }
        // 첫 전송은 0–2초 지터 뒤에. 기동할 때 BACnet 장비 여럿이 한 순간에 몰리지 않게 한다(JitteredTrigger 와 같은 폭).
        long jitterMs = ThreadLocalRandom.current().nextLong(0, 2000);
        iAmTask = ctx.executor().scheduleAtFixedRate(() -> broadcastIAm(ctx, dest),
                jitterMs, interval * 1000L, TimeUnit.MILLISECONDS);
        LoggerFactory.getLogger("io").info("BACnet I-Am every {}s to {} for device {}({}).",
                interval, dest, device.getName(), device.getId());
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        // DISCONNECT 로 채널을 닫은 경우도 여기로 온다. 장비를 멈출 때는 이벤트 루프가 내려가며 같이 취소된다.
        if (iAmTask != null) {
            iAmTask.cancel(false);
            iAmTask = null;
        }
        super.channelInactive(ctx);
    }

    /** 설정의 iAmInterval. 비었거나 없거나 정수가 아니거나 0 이하면 0(끔) — DB 를 직접 고쳐도 기동을 막지 않는다 */
    private int iAmIntervalSeconds() {
        Object raw = getTarget().getDevice().getCommunicationSettings().get("iAmInterval");
        if (raw == null) return 0;
        String t = raw.toString().trim();
        try {
            // JSON 숫자는 30.0 으로 올 수 있다
            double v = Double.parseDouble(t);
            return v >= 1 && v == Math.rint(v) ? (int) Math.min(v, Integer.MAX_VALUE / 1000) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * I-Am 한 번. Who-Is 응답과 같은 패킷에 BVLC 만 Original-Broadcast(0x0b).
     * System Error 가 걸려 있으면 이번 회차는 건너뛴다(§3.5). 예외가 새면 scheduleAtFixedRate 가 멈추므로 전부 잡는다.
     */
    private void broadcastIAm(ChannelHandlerContext ctx, InetSocketAddress dest) {
        try {
            if (!ctx.channel().isActive() || getTarget().getActiveSystemError() != null) return;
            Device device = getTarget().getDevice();
            int instance = Integer.parseInt(device.getCommunicationSettings().get("deviceInstanceId").toString());
            ByteBuf buf = BACnetIAm.encode(instance, BACNET_BVLC_FUNCTION_ORIGINAL_BROADCAST_NPDU);
            if (device.isLogEnabled()) {
                ByteBufUtils.writeTXPacketLog(buf, getClass().getSimpleName(), getTarget().getPacketLogger());
            }
            ctx.writeAndFlush(new DatagramPacket(buf, dest)).addListener(f -> {
                if (f.isSuccess()) {
                    setTxCounter(getTxCounter() + 1);
                    if (iAmFailing) {
                        iAmFailing = false;
                        LoggerFactory.getLogger("io").info("BACnet I-Am to {} sent again for device {}({}).",
                                dest, device.getName(), device.getId());
                    }
                } else {
                    iAmFailed(dest, f.cause());
                }
            });
        } catch (Exception e) {
            iAmFailed(dest, e);
        }
    }

    private void iAmFailed(InetSocketAddress dest, Throwable cause) {
        if (iAmFailing) return;
        iAmFailing = true;
        Device device = getTarget().getDevice();
        LoggerFactory.getLogger("io").warn("BACnet I-Am to {} failed for device {}({}): {}. Retrying every period; this is logged once.",
                dest, device.getName(), device.getId(), String.valueOf(cause));
    }

    @Override
    protected void generateBuffer(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof BACnetPacket) {
            if (msg instanceof BACnetWhois) {
                Device myDevice = getTarget().getDevice();
                ByteBuf buf = ((BACnetWhois) msg).encodeBACnetIAmDeviceResponse(myDevice);
                if (buf != null) {
                    sendBuffer = buf.copy();
                }
            } else if (msg instanceof BACnetReadProperty) {
                BACnetReadProperty readProperty = (BACnetReadProperty) msg;
                int instanceNumber = readProperty.getOid().getInstance_number();

                Device myDevice = getTarget().getDevice();
                int myDeviceInstanceId = Integer
                        .parseInt(myDevice.getCommunicationSettings().get("deviceInstanceId").toString());
                // Device 객체는 OID 인스턴스로, 그 외 객체는 목적지 주소(DADR)로 대상 장비를 식별한다.
                int targetInstanceId = (readProperty.getOid().getObject_type() == BACNET_OBJECT_TYPE_device
                        ? instanceNumber
                        : resolveTargetInstance(readProperty, myDeviceInstanceId));

                if (myDeviceInstanceId == targetInstanceId) {
                    ByteBuf buf = readProperty.encodeBACnetReadPropertyResponse(myDevice);
                    if (buf != null) {
                        sendBuffer = buf.copy();
                    } else {
                        LoggerFactory.getLogger("io").error("BACnet error occur process readProperty {}", getSender());
                        BACnetError error = getBACnetError();
                        sendBuffer = error.encodeBACnetError(
                                myDevice,
                                readProperty.getBacnetAPDU().getInvoke_id(),
                                readProperty.getBacnetAPDU().getService_choice());
                    }
                } else {
                    forwardToCorrectServer(targetInstanceId, msg);
                }
            } else if (msg instanceof BACnetReadPropertyMultiple) {
                BACnetReadPropertyMultiple readPropertyMultiple = (BACnetReadPropertyMultiple) msg;

                Device myDevice = getTarget().getDevice();
                int myDeviceInstanceId = Integer
                        .parseInt(myDevice.getCommunicationSettings().get("deviceInstanceId").toString());
                int targetInstanceId = resolveTargetInstance(readPropertyMultiple, myDeviceInstanceId);

                if (myDeviceInstanceId == targetInstanceId) {
                    ByteBuf buf = readPropertyMultiple.encodeBACnetReadPropertyMultipleResponse(myDevice);
                    if (buf != null) {
                        sendBuffer = buf.copy();
                    } else {
                        LoggerFactory.getLogger("io").error("BACnet error occur process readPropertyMultiple {}", getSender());
                        BACnetError error = getBACnetError();
                        sendBuffer = error.encodeBACnetError(
                                myDevice,
                                readPropertyMultiple.getBacnetAPDU().getInvoke_id(),
                                readPropertyMultiple.getBacnetAPDU().getService_choice());
                    }
                } else {
                    forwardToCorrectServer(targetInstanceId, msg);
                }
            } else if (msg instanceof BACnetWriteProperty) {
                BACnetWriteProperty writeProperty = (BACnetWriteProperty) msg;

                Device myDevice = getTarget().getDevice();
                int myDeviceInstanceId = Integer
                        .parseInt(myDevice.getCommunicationSettings().get("deviceInstanceId").toString());
                int targetInstanceId = resolveTargetInstance(writeProperty, myDeviceInstanceId);

                if (myDeviceInstanceId == targetInstanceId) {
                    List<Simulation> simulationList = bacnetService.getSimulationMap().get(myDevice.getId());
                    if (simulationList != null) {
                        simulationList.stream()
                                // 형식이 틀린 target 은 걸러낸다. requireNonNull 이던 때는 잘못된 시뮬레이션
                                // 하나가 이 장비의 WriteProperty 처리를 통째로 막았다.
                                .filter(e -> BACnetObjectIdentifier.matches(e.getTarget(), writeProperty.getOid()))
                                .findAny().ifPresent(s -> {
                                    ByteBuf buf = writeProperty.encodeBACnetWritePropertyResponse(myDevice);
                                    // 쓰기 먼저, 정지는 실제로 썼을 때만. 예전에는 정지를 먼저 걸어서
                                    // lock 에 막혀 쓰지 못한 제어에도 정지가 남았다. 응답은 그대로 나간다.
                                    boolean applied = false;
                                    try {
                                        BACnetData bacnetData = (BACnetData) getTarget().getServerData();
                                        applied = bacnetData.setServerData(s,
                                                (double) writeProperty.getValue().getValue(),
                                                ServerDataChangeSource.PROTOCOL_WRITE);
                                    } catch (Exception ex) {
                                        LoggerFactory.getLogger("io").error("BACnet setServerData failed for target {}", s.getTarget(), ex);
                                    }
                                    if (applied) simulationService.applyStopOnControl(s);
                                    if (buf != null) {
                                        sendBuffer = buf.copy();
                                    } else {
                                        LoggerFactory.getLogger("io").error("BACnet error occur process writePropertyMultiple {}", getSender());
                                        BACnetError bacnetError = getBACnetError();
                                        sendBuffer = bacnetError.encodeBACnetError(
                                                myDevice,
                                                writeProperty.getBacnetAPDU().getInvoke_id(),
                                                writeProperty.getBacnetAPDU().getService_choice());
                                    }
                                });
                    }
                } else {
                    forwardToCorrectServer(targetInstanceId, msg);
                }
            }
        }
    }

    /**
     * 요청의 목적지 주소(DADR) 마지막 바이트로 대상 장비 인스턴스를 정한다.
     * 장비는 로컬 장비로 알리므로 클라이언트는 보통 DADR 없이 장비 포트로 직접 보낸다. 그러면 이 소켓의 장비가 처리한다.
     * DADR 이 있는 요청(예전 "네트워크 2" 주소를 기억한 클라이언트)은 그 인스턴스 장비로 넘긴다.
     */
    private int resolveTargetInstance(BACnetPacket packet, int localInstanceId) {
        byte[] dadr = packet.getBacnetNPDU().getDadr();
        if (dadr != null && dadr.length > 0) {
            return dadr[dadr.length - 1] & 0xFF;
        }
        return localInstanceId;
    }

    private void forwardToCorrectServer(int targetInstanceId, Object msg) {
        IOServer targetServer = bacnetService.getBacnetServerMap().get(targetInstanceId);
        if (targetServer != null) {
            for (ChannelInboundHandlerAdapter handler : targetServer.getHandlers()) {
                if (handler instanceof BACnetHandler) {
                    BACnetHandler targetHandler = (BACnetHandler) handler;
                    InetSocketAddress originalSender = this.getSender();
                    targetHandler.getContext().executor().execute(() -> {
                        targetHandler.setSender(originalSender);
                        targetHandler.channelRead(targetHandler.getContext(), msg);
                    });
                }
            }
        }
    }

    private static BACnetError getBACnetError() {
        BACnetUnsignedInteger errorClass = new BACnetUnsignedInteger(0);
        errorClass.setTagClass(BACNET_TAG_CLASS_APPLICATION);
        errorClass.setTagNumber(BACNET_APPLICATION_TAG_NUMBER_ENUMERATED);
        errorClass.setLength((byte) 1);

        BACnetUnsignedInteger errorCode = new BACnetUnsignedInteger(0);
        errorCode.setTagClass(BACNET_TAG_CLASS_APPLICATION);
        errorCode.setTagNumber(BACNET_APPLICATION_TAG_NUMBER_ENUMERATED);
        errorCode.setLength((byte) 1);

        return new BACnetError(errorClass, errorCode);
    }
}
