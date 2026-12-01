package com.onionsoftware.mk119.commtestsuite.io.opcua;

import io.netty.channel.Channel;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.UaException;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.transport.server.OpcServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 장비 하나의 OPC UA TCP 전송 계층. Milo 의 {@link OpcTcpServerTransport} 를 감싼다(docs/OPC_UA_SIMULATION_DESIGN.md §3.1·§7.2).
 * <ul>
 *   <li>bind: Milo 가 넘긴 context 를 {@link CtsApplicationContext} 로 감싸 System Error 를 건다</li>
 *   <li>unbind/rebind: DISCONNECT. 서버를 다시 만들지 않고 리스너와 연결만 내렸다 올린다</li>
 *   <li>DISCARD·GARBAGE 로 붙잡아 둔 응답을 에러가 풀릴 때 정리한다</li>
 *   <li>연결된 클라이언트(원격 주소 → 접속 시각)를 센다. 대시보드의 Clients</li>
 * </ul>
 * 이벤트 루프·executor 는 Milo 가 모든 OPC UA 장비와 나눠 쓰는 것이다. 여기서 막히는 일을 하지 않는다.
 */
public class CtsTransport implements OpcServerTransport {

    private final OpcUaIOServer server;
    private final OpcTcpServerTransport inner;
    private final Map<InetSocketAddress, Long> clients = new ConcurrentHashMap<>();
    /** DISCARD·GARBAGE 로 답하지 않은 요청. 풀 때 Bad_Timeout 으로 끝낸다 */
    private final List<CompletableFuture<UaResponseMessageType>> held = new CopyOnWriteArrayList<>();

    private ServerApplicationContext context;
    private InetSocketAddress address;
    private volatile boolean bound;
    /** 마지막 bind 실패 사유. 대시보드의 bind error */
    private volatile String bindError;

    public CtsTransport(OpcUaIOServer server) {
        this.server = server;
        this.inner = new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder()
                .setChannelPipelineCustomizer(pipeline -> track(pipeline.channel()))
                .build());
    }

    private void track(Channel channel) {
        if (!(channel.remoteAddress() instanceof InetSocketAddress)) return;
        InetSocketAddress remote = (InetSocketAddress) channel.remoteAddress();
        clients.put(remote, System.currentTimeMillis());
        channel.closeFuture().addListener(f -> clients.remove(remote));
    }

    @Override
    public synchronized void bind(ServerApplicationContext applicationContext, InetSocketAddress bindAddress) throws Exception {
        this.context = applicationContext;
        this.address = bindAddress;
        try {
            inner.bind(new CtsApplicationContext(applicationContext, server, this), bindAddress);
            bound = true;
            bindError = null;
        } catch (Exception e) {
            bindError = describe(e);
            throw e;
        }
    }

    @Override
    public synchronized void unbind() {
        bound = false;
        inner.unbind();
    }

    /** DISCONNECT 가 풀릴 때. 기억한 context·주소로 다시 연다 */
    public synchronized void rebind() throws Exception {
        if (context == null || address == null) return;
        bind(context, address);
    }

    public boolean isBound() {
        return bound;
    }

    public String getBindError() {
        return bindError;
    }

    public Map<InetSocketAddress, Long> getClients() {
        return clients;
    }

    /** 답하지 않고 붙잡아 둘 응답 */
    CompletableFuture<UaResponseMessageType> hold() {
        CompletableFuture<UaResponseMessageType> f = new CompletableFuture<>();
        held.add(f);
        f.whenComplete((r, e) -> held.remove(f));
        return f;
    }

    /**
     * 붙잡아 둔 응답을 정리한다. 클라이언트는 이미 시간 초과로 본 요청이라 Bad_Timeout 으로 끝낸다(§7.2).
     * 서버에 Publish 가 쌓여 있지 않게 하는 것이 목적이다.
     */
    public int releaseHeld() {
        int n = 0;
        for (CompletableFuture<UaResponseMessageType> f : held) {
            if (f.completeExceptionally(new UaException(StatusCodes.Bad_Timeout))) n++;
        }
        held.clear();
        if (n > 0) LoggerFactory.getLogger("io").debug("Released {} held OPC UA response(s).", n);
        return n;
    }

    int heldCount() {
        return held.size();
    }

    private static String describe(Exception e) {
        Throwable t = e;
        while (t.getCause() != null && t.getMessage() == null) t = t.getCause();
        String m = t.getMessage();
        return m == null || m.isEmpty() ? t.getClass().getSimpleName() : m;
    }
}
