package com.onionsoftware.mk119.commtestsuite.io.netty;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.core.rolling.FixedWindowRollingPolicy;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy;
import ch.qos.logback.core.util.FileSize;
import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.SystemError;
import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;
import com.onionsoftware.mk119.commtestsuite.enums.Transport;
import com.onionsoftware.mk119.commtestsuite.io.netty.decoder.udp.MkUDPDecoder;
import com.onionsoftware.mk119.commtestsuite.io.netty.handler.MkHandler;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.*;
import java.util.concurrent.CopyOnWriteArrayList;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import lombok.Getter;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.onionsoftware.mk119.commtestsuite.web.bean.ErrorStateStats;

@Getter
@Setter
public class IOServer extends Thread {
    private final Device device;
    EventLoopGroup bossGroup;
    EventLoopGroup workerGroup;

    private ServerData serverData;
    private final List<ServerDataListener> serverDataListeners = new CopyOnWriteArrayList<>();
    private List<ChannelInboundHandlerAdapter> decoders;
    private List<ChannelInboundHandlerAdapter> handlers;

    @Autowired
    IOServerFactory ioServerFactory;

    @Setter
    private org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler taskScheduler;

    Map<InetSocketAddress, Long> sessions = new HashMap<>();

    private Logger packetLogger;

    // ── 시스템 에러 플래그 ──
    /** 현재 활성화된 시스템 에러 (null이면 정상 상태) */
    private volatile SystemError activeSystemError;
    /** 시스템 에러 만료 시각 (System.currentTimeMillis 기준) */
    private volatile long errorExpireTime;

    // ── 에러 상태 점유 시간 누적 (서버 기동 또는 마지막 에러 구성 변경부터) ──
    /**
     * 누적을 시작한 시각. 처음은 IOServer 인스턴스 생성 시점이고, 에러를 추가·수정·삭제하거나 켜고 끄면 그 시각으로 다시 잡는다.
     * 오래 떠 있던 서버에 에러를 새로 걸면 그 전의 평시 시간이 섞여 NORMAL 비율이 부풀기 때문이다.
     */
    private long statsSince = System.currentTimeMillis();
    /** statsSince 가 에러 구성 변경으로 다시 잡힌 것인지 (화면의 기준 문구에 쓴다). */
    private boolean statsResetByErrorChange = false;
    /** 평시(NORMAL) 상태의 누적 시간 (ms). */
    private long normalDurationMs = 0;
    /** 각 시스템 에러 모드별 누적 시간 (ms). */
    private final EnumMap<ErrorMode, Long> errorDurationMs = new EnumMap<>(ErrorMode.class);
    /** 현재 상태(NORMAL 또는 activeSystemError)가 시작된 시각. */
    private long currentStateStart = System.currentTimeMillis();

    // ── 포트 언바인드/리바인드 지원 ──
    /** 서버 채널 참조 (TCP/UDP 공통) */
    private volatile Channel serverChannel;
    /** TCP 서버 부트스트랩 (리바인드 시 재사용) */
    private ServerBootstrap serverBootstrap;

    // ── 대시보드용 상태 ──
    /** 인스턴스를 만든 시각. 기동 직후 아직 바인드 전인 때를 '포트 닫힘' 과 가르는 데 쓴다. */
    private final long createdAt = System.currentTimeMillis();
    /** 마지막으로 패킷을 받은 시각(epoch ms). 0 이면 아직 받은 적이 없다. 디코더가 찍는다. */
    private volatile long lastRxAt;
    /** 포트를 열지 못한 사유. 열리면 null 로 돌아간다. */
    private volatile String bindError;

    public IOServer(Device device) {
        this.device = device;
        this.setName(device.getName() + "[" + device.getHost() + ":" + device.getPort() + "(" + device.getTransport()
                + ")]");
        // daemon으로 지정해서 JVM 종료(예: 콘솔 Ctrl+C)를 붙잡지 않도록 함. 정상 종료 경로는 @PreDestroy → stopServer().
        this.setDaemon(true);

        if (getDevice().isLogEnabled()) {
            try {
                String logFileName = new File(".").getCanonicalPath() + "/logs/packet/" + device.getName() + ".log";
                String loggerName = "cts.packet-" + device.getId();
                LoggerContext loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
                RollingFileAppender rfAppender = new RollingFileAppender();
                rfAppender.setContext(loggerContext);
                rfAppender.setFile(logFileName);

                FixedWindowRollingPolicy rollingPolicy = new FixedWindowRollingPolicy();
                rollingPolicy.setContext(loggerContext);
                rollingPolicy.setParent(rfAppender);
                rollingPolicy.setFileNamePattern(logFileName + ".%i");
                rollingPolicy.setMinIndex(1);
                rollingPolicy.setMaxIndex(10);
                rollingPolicy.start();

                SizeBasedTriggeringPolicy triggeringPolicy = new SizeBasedTriggeringPolicy();
                triggeringPolicy.setMaxFileSize(FileSize.valueOf("10MB"));
                triggeringPolicy.start();

                PatternLayoutEncoder encoder = new PatternLayoutEncoder();
                encoder.setContext(loggerContext);
                encoder.setPattern("%d{yy-MM-dd HH:mm:ss} %-5p : %m%n");
                encoder.start();

                rfAppender.setEncoder(encoder);
                rfAppender.setRollingPolicy(rollingPolicy);
                rfAppender.setTriggeringPolicy(triggeringPolicy);

                rfAppender.start();

                ch.qos.logback.classic.Logger logbackLogger = loggerContext.getLogger(loggerName);
                logbackLogger.setAdditive(true);
                logbackLogger.detachAndStopAllAppenders();
                logbackLogger.addAppender(rfAppender);

                packetLogger = LoggerFactory.getLogger(loggerName);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }

    }

    @Override
    public void run() {
        decoders = new ArrayList<>();
        handlers = new ArrayList<>();
        bossGroup = new NioEventLoopGroup(1);
        workerGroup = new NioEventLoopGroup(1);

        if (device.getTransport() == Transport.TCP) {
            serverBootstrap = new ServerBootstrap().group(bossGroup, workerGroup)
                    .localAddress(device.getHost(), device.getPort());
            serverBootstrap.channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 1024)
                    .option(ChannelOption.AUTO_CLOSE, true)
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_SNDBUF, 16384);
            serverBootstrap.childHandler(new ChannelInitializer<SocketChannel>() {
                @Override
                protected void initChannel(SocketChannel ch) {
                    constructPipeline(ch);
                }
            });

            try {
                bindServer();
                // closeFuture 대신 interrupt 대기로 변경 — 포트 언바인드/리바인드를 지원하기 위함
                synchronized (this) {
                    while (!Thread.currentThread().isInterrupted()) {
                        this.wait();
                    }
                }
            } catch (InterruptedException e) {
                LoggerFactory.getLogger("io").warn("Server for device {} interrupted.", device.getName());
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                bindError = describe(e);
                LoggerFactory.getLogger("io").error("General exception to initialize TCP server.", e);
            } finally {
                if (serverChannel != null && serverChannel.isOpen()) {
                    serverChannel.close();
                }
                bossGroup.shutdownGracefully();
                workerGroup.shutdownGracefully();
            }
        } else if (device.getTransport() == Transport.UDP) {
            Bootstrap bootstrap = new Bootstrap().localAddress(device.getHost(), device.getPort());
            bootstrap.group(bossGroup).channel(NioDatagramChannel.class)
                    .option(ChannelOption.AUTO_CLOSE, true)
                    .option(ChannelOption.SO_BROADCAST, true)
                    .option(ChannelOption.SO_REUSEADDR, true)
                    .option(ChannelOption.SO_SNDBUF, 16384);
            bootstrap.handler(new ChannelInitializer<DatagramChannel>() {
                @Override
                protected void initChannel(DatagramChannel ch) {
                    constructPipeline(ch);
                }
            });

            try {
                ChannelFuture f = bootstrap.bind().sync();
                serverChannel = f.channel();
                bindError = null;
                f.channel().closeFuture().sync();
            } catch (InterruptedException e) {
                LoggerFactory.getLogger("io").warn("Server for device {} interrupted.", device.getName());
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                bindError = describe(e);
                LoggerFactory.getLogger("io").error("General exception to initialize UDP server.", e);
            } finally {
                bossGroup.shutdownGracefully();
            }
        }
    }

    private void constructPipeline(Channel channel) {
        ChannelPipeline pipeline = channel.pipeline();
        device.getCommunicationSettings().put("transport", device.getTransport().name());
        ChannelInboundHandlerAdapter decoder = ioServerFactory.decoder(device, this);
        MkHandler handler = ioServerFactory.handler(device, this);
        if (device.getTransport() == Transport.UDP) {
            ((MkUDPDecoder) decoder).setHandler(handler);
        }
        getDecoders().add(decoder);
        getHandlers().add(handler);

        pipeline.addLast(decoder);
        pipeline.addLast(handler);

        // UDP 서버 채널은 remoteAddress 가 null 이다 — 세션 맵은 "클라이언트" 추적용이므로 넣지 않는다.
        InetSocketAddress remote = (InetSocketAddress) channel.remoteAddress();
        if (remote != null) {
            sessions.put(remote, System.currentTimeMillis());
        }
    }

    // ── 시스템 에러 관리 메서드 ──

    /**
     * 시스템 에러를 활성화한다. 에러의 durationSeconds 동안 해당 에러 동작이 유지된다.
     * DISCONNECT 모드인 경우 포트를 언바인드하고 기존 연결을 모두 종료한다.
     */
    public synchronized void activateSystemError(SystemError error) {
        int durationSeconds = error.getDurationSeconds();
        // 상태 전이 전에 현재 상태(NORMAL)의 경과 시간을 누적한다.
        flushStateDuration();
        this.activeSystemError = error;
        this.errorExpireTime = System.currentTimeMillis() + durationSeconds * 1000L;

        LoggerFactory.getLogger("io").info("System error activated on device {}({}): mode={}, duration={}s", device.getName(), device.getId(), error.getMode(), durationSeconds);

        if (error.getMode() == ErrorMode.DISCONNECT) {
            unbindPort();
        }

        // 지정된 시간 이후 자동으로 에러를 해제하는 독립 스케줄 등록
        // Netty EventLoop(bossGroup)에서 sync() 호출 시 BlockingOperationException이 발생할 수 있으므로
        // Spring의 ThreadPoolTaskScheduler를 사용하여 안전하게 별도 스레드에서 복구를 수행합니다.
        taskScheduler.schedule(() -> {
            if (this.activeSystemError == error) {
                deactivateSystemError();
            }
        }, new java.util.Date(System.currentTimeMillis() + durationSeconds * 1000L));
    }

    /**
     * 현재 활성 시스템 에러를 조회한다. 만료 시 자동으로 해제하고 복구한다.
     */
    public synchronized SystemError getActiveSystemError() {
        return activeSystemError;
    }

    /**
     * 시스템 에러가 활성 상태인지 확인한다 (스케줄러에서 중복 방지용).
     */
    public boolean isSystemErrorActive() {
        return getActiveSystemError() != null;
    }

    /**
     * 시스템 에러를 비활성화하고 정상 상태로 복구한다.
     * DISCONNECT 모드였던 경우 포트를 재바인드한다.
     */
    public synchronized void deactivateSystemError() {
        SystemError previous = activeSystemError;
        if (previous == null) {
            return;
        }
        // 상태 전이 전에 현재 에러 모드의 경과 시간을 누적한다.
        flushStateDuration();
        activeSystemError = null;

        LoggerFactory.getLogger("io").info("System error deactivated on device {}({}). Resuming normal operation.", device.getName(), device.getId());

        if (previous.getMode() == ErrorMode.DISCONNECT) {
            rebindPort();
        }
    }

    // ── 에러 상태 점유 시간 집계 ──

    /**
     * 현재 상태(NORMAL 또는 activeSystemError)가 시작된 시점부터 지금까지의 경과 시간을
     * 해당 버킷에 누적하고 시작 시각을 리셋한다. 호출자는 synchronized 컨텍스트여야 한다.
     */
    private void flushStateDuration() {
        long now = System.currentTimeMillis();
        long elapsed = now - currentStateStart;
        if (elapsed > 0) {
            if (activeSystemError == null) {
                normalDurationMs += elapsed;
            } else {
                errorDurationMs.merge(activeSystemError.getMode(), elapsed, Long::sum);
            }
        }
        currentStateStart = now;
    }

    /**
     * 점유 시간 누적을 지금부터 다시 시작한다. 에러 구성이 바뀔 때 부른다.
     * 지금 걸려 있는 시스템 에러는 그대로 두고, 그 에러의 시간도 지금부터 센다.
     */
    public synchronized void resetErrorStateStats() {
        long now = System.currentTimeMillis();
        normalDurationMs = 0;
        errorDurationMs.clear();
        currentStateStart = now;
        statsSince = now;
        statsResetByErrorChange = true;
    }

    /**
     * 누적 시작(서버 기동 또는 마지막 에러 구성 변경) 이후 각 에러 상태의 누적 점유 시간을 스냅샷으로 반환한다.
     * 아직 flush 되지 않은 현재 상태의 경과 시간도 포함한다.
     */
    public synchronized ErrorStateStats getErrorStateStats() {
        long now = System.currentTimeMillis();
        long currentElapsed = Math.max(0, now - currentStateStart);
        long normal = normalDurationMs;
        EnumMap<ErrorMode, Long> perMode = new EnumMap<>(errorDurationMs);
        if (activeSystemError == null) {
            normal += currentElapsed;
        } else {
            perMode.merge(activeSystemError.getMode(), currentElapsed, Long::sum);
        }
        ErrorStateStats stats = new ErrorStateStats();
        stats.setUptimeMs(now - statsSince);
        stats.setSinceErrorChange(statsResetByErrorChange);
        stats.setNormalMs(normal);
        stats.setDiscardMs(perMode.getOrDefault(ErrorMode.DISCARD, 0L));
        stats.setTimeoutMs(perMode.getOrDefault(ErrorMode.TIMEOUT, 0L));
        stats.setGarbageMs(perMode.getOrDefault(ErrorMode.GARBAGE, 0L));
        stats.setDisconnectMs(perMode.getOrDefault(ErrorMode.DISCONNECT, 0L));
        return stats;
    }

    // ── 포트 언바인드/리바인드 ──

    /**
     * 서버 포트를 임시로 언바인드한다. 기존 연결도 모두 종료한다.
     * 클라이언트는 Connection Refused를 받게 된다.
     * 전송 계층이 다른 장비(OPC UA)는 재정의한다.
     */
    protected void unbindPort() {
        // 기존 연결 모두 종료
        for (ChannelInboundHandlerAdapter handler : handlers) {
            if (handler instanceof MkHandler) {
                ChannelHandlerContext ctx = ((MkHandler) handler).getContext();
                if (ctx != null) {
                    ctx.close();
                }
            }
        }

        // 서버 채널 닫기 (포트 언바인드)
        if (serverChannel != null && serverChannel.isOpen()) {
            serverChannel.close().addListener(f -> {
                if (f.isSuccess()) {
                    LoggerFactory.getLogger("io").info("Port unbound for device {}({}) - DISCONNECT error active.", device.getName(), device.getId());
                }
            });
        }
    }

    /**
     * 서버 포트를 재바인드한다. DISCONNECT 에러가 해제된 후 호출된다.
     * 전송 계층이 다른 장비(OPC UA)는 재정의한다.
     */
    protected void rebindPort() {
        try {
            bindServer();
            LoggerFactory.getLogger("io").info("Port rebound for device {}({}) - DISCONNECT error resolved.", device.getName(), device.getId());
        } catch (Exception e) {
            bindError = describe(e);
            LoggerFactory.getLogger("io").error("Failed to rebind port for device {}({}).", device.getName(), device.getId(), e);
        }
    }

    /**
     * 서버 채널을 바인드한다 (TCP용).
     */
    private void bindServer() throws InterruptedException {
        if (serverBootstrap != null) {
            ChannelFuture f = serverBootstrap
                    .bind(new InetSocketAddress(device.getHost(), device.getPort())).sync();
            serverChannel = f.channel();
            bindError = null;
        }
    }

    /** 디코더가 패킷을 받을 때마다 부른다. */
    public void markRx() {
        lastRxAt = System.currentTimeMillis();
    }

    /** 서버 채널이 열려 있는지. DISCONNECT 에러로 일부러 닫은 동안에도 false 다. */
    public boolean isListening() {
        Channel channel = serverChannel;
        return channel != null && channel.isActive();
    }

    protected static String describe(Exception e) {
        String message = e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    public void stopServer() {
        this.interrupt();
    }

    /**
     * 시동이 끝날 때까지 기다린다. Netty 장비는 기다리지 않는다(장비마다 이벤트 루프를 갖고 있어 멈출 때 소켓도 함께 닫힌다).
     * OPC UA 는 공용 이벤트 루프라 시동과 정지를 요청과 동기로 맞춘다(OpcUaIOServer).
     */
    public void awaitStarted() {
    }

    // ── ServerData 리스너 인프라 ──

    /**
     * ServerData 세터를 커스텀으로 정의해 Lombok 자동 생성 setter를 대체한다.
     * 세팅과 동시에 ServerData → IOServer 역참조를 자동으로 wire한다.
     */
    public void setServerData(ServerData serverData) {
        this.serverData = serverData;
        if (serverData != null) {
            serverData.setIoServer(this);
        }
    }

    public void addServerDataListener(ServerDataListener listener) {
        serverDataListeners.add(listener);
    }

    public void removeServerDataListener(ServerDataListener listener) {
        serverDataListeners.remove(listener);
    }

    /** ServerData 의 lock 칸 집합이 바뀌었을 때 호출한다. 리스너 예외는 격리한다. */
    public void fireLocksChanged(Set<String> locks) {
        for (ServerDataListener listener : serverDataListeners) {
            try {
                listener.onLocksChanged(this, locks);
            } catch (Exception e) {
                LoggerFactory.getLogger("io").error("ServerDataListener {} failed on lock change for device {}({}).", listener.getClass().getSimpleName(), device.getName(), device.getId(), e);
            }
        }
    }

    /** ServerData가 변경 시점에 호출한다. 리스너 예외는 격리해 다른 리스너에 영향이 없도록 한다. */
    public void fireServerDataChanged(ServerDataEvent event) {
        for (ServerDataListener listener : serverDataListeners) {
            try {
                listener.onServerDataChanged(event);
            } catch (Exception e) {
                LoggerFactory.getLogger("io").error("ServerDataListener {} failed for device {}({}).", listener.getClass().getSimpleName(), device.getName(), device.getId(), e);
            }
        }
    }

}
