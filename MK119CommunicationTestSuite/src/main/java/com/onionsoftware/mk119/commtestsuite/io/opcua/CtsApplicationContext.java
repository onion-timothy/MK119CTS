package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.db.bean.error.GarbageError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.SystemError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.TimeoutError;
import io.netty.buffer.Unpooled;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.channel.SecurityKeysListener;
import org.eclipse.milo.opcua.stack.core.encoding.EncodingContext;
import org.eclipse.milo.opcua.stack.core.security.CertificateManager;
import org.eclipse.milo.opcua.stack.core.types.UaRequestMessageType;
import org.eclipse.milo.opcua.stack.core.types.UaResponseMessageType;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteResponse;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.eclipse.milo.opcua.stack.transport.server.ServerApplicationContext;
import org.eclipse.milo.opcua.stack.transport.server.ServiceRequestContext;
import org.slf4j.Logger;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Milo 의 {@link ServerApplicationContext} 를 감싼다. 서비스 요청이 모두 이곳을 지난다(docs/OPC_UA_SIMULATION_DESIGN.md §7.2).
 * <ul>
 *   <li>System Error: 응답 바이트가 아니라 서비스 응답에 건다. DISCARD 는 답하지 않고, TIMEOUT 은 늦게 답하고,
 *       GARBAGE 는 응답 대신 무작위 바이트를 쓴다. DISCONNECT 는 {@link CtsTransport#unbind()} 가 맡는다</li>
 *   <li>마지막 수신 시각(대시보드의 Last RX)</li>
 *   <li>서비스 로그(§3.4): 장비의 log 가 켜져 있으면 요청·응답을 한 줄씩 남긴다</li>
 * </ul>
 * Hello·OpenSecureChannel 은 이 아래 계층이라 지나지 않는다.
 * <p>
 * 이 메서드는 모든 OPC UA 장비가 나눠 쓰는 스레드에서 불린다. 잠들지 않는다 — TIMEOUT 도 응답을 나중에 끝낼 뿐이다.
 */
class CtsApplicationContext implements ServerApplicationContext {

    private final ServerApplicationContext delegate;
    private final OpcUaIOServer server;
    private final CtsTransport transport;

    CtsApplicationContext(ServerApplicationContext delegate, OpcUaIOServer server, CtsTransport transport) {
        this.delegate = delegate;
        this.server = server;
        this.transport = transport;
    }

    @Override
    public CompletableFuture<UaResponseMessageType> handleServiceRequest(ServiceRequestContext rc, UaRequestMessageType request) {
        server.markRx();
        Logger log = server.getPacketLogger();
        if (log != null) log.info("RX {} from {}", describe(request), rc.getChannel().remoteAddress());

        SystemError error = server.getActiveSystemError();
        if (error != null) {
            switch (error.getMode()) {
                case DISCARD:
                    if (log != null) log.info("TX (none) — dropped by DISCARD error");
                    return transport.hold();
                case GARBAGE: {
                    int length = Math.max(1, ((GarbageError) error).getLength());
                    byte[] junk = new byte[length];
                    ThreadLocalRandom.current().nextBytes(junk);
                    rc.getChannel().writeAndFlush(Unpooled.wrappedBuffer(junk));
                    if (log != null) log.info("TX {} random byte(s) instead of the response — GARBAGE error", length);
                    return transport.hold();
                }
                case TIMEOUT: {
                    int delay = Math.max(0, ((TimeoutError) error).getDelaySeconds());
                    if (log != null) log.info("TX delayed {}s by TIMEOUT error", delay);
                    return CompletableFuture.supplyAsync(() -> null, CompletableFuture.delayedExecutor(delay, TimeUnit.SECONDS))
                            .thenCompose(x -> forward(rc, request, log));
                }
                default:
                    break;
            }
        }
        return forward(rc, request, log);
    }

    private CompletableFuture<UaResponseMessageType> forward(ServiceRequestContext rc, UaRequestMessageType request, Logger log) {
        CompletableFuture<UaResponseMessageType> f = delegate.handleServiceRequest(rc, request);
        if (request instanceof WriteRequest) f = f.thenApply(CtsApplicationContext::notWritable);
        if (log != null) {
            f.whenComplete((response, e) -> {
                if (e != null) log.info("TX {} — {}", responseName(request), e.getMessage());
                else log.info("TX {}", describe(response));
            });
        }
        return f;
    }

    /**
     * 읽기 전용 노드에 쓴 결과를 Bad_NotWritable 로 낸다(§6.6).
     * <p>
     * Milo 는 AccessLevel 보다 UserAccessLevel 을 먼저 보고 Bad_UserAccessDenied 로 거절한다. CTS 는 사용자별 권한(역할)을 두지 않아
     * Anonymous 든 UserName(3단계)이든 UserAccessLevel 이 곧 AccessLevel 이다. 그래서 Value 쓰기의 Bad_UserAccessDenied 는
     * "노드가 읽기 전용" 이란 뜻이고, 장비의 성질을 알리는 표준 코드로 바꾼다. 사용자별 권한을 넣게 되면 이 변환을 다시 본다.
     */
    private static UaResponseMessageType notWritable(UaResponseMessageType response) {
        if (!(response instanceof WriteResponse)) return response;
        WriteResponse w = (WriteResponse) response;
        StatusCode[] results = w.getResults();
        if (results == null) return response;
        boolean changed = false;
        StatusCode[] out = results.clone();
        for (int i = 0; i < out.length; i++) {
            if (out[i] != null && out[i].value() == StatusCodes.Bad_UserAccessDenied) {
                out[i] = new StatusCode(StatusCodes.Bad_NotWritable);
                changed = true;
            }
        }
        return changed ? new WriteResponse(w.getResponseHeader(), out, w.getDiagnosticInfos()) : response;
    }

    // ── 서비스 로그 ────────────────────────────────────────────────

    private static String describe(UaRequestMessageType request) {
        String name = request.getClass().getSimpleName();
        if (request instanceof ReadRequest) {
            ReadValueId[] ids = ((ReadRequest) request).getNodesToRead();
            return name + " — " + (ids == null ? 0 : ids.length) + " node(s)";
        }
        if (request instanceof WriteRequest) {
            WriteValue[] values = ((WriteRequest) request).getNodesToWrite();
            StringBuilder sb = new StringBuilder(name).append(" —");
            if (values != null) {
                for (int i = 0; i < values.length && i < 10; i++) {
                    WriteValue w = values[i];
                    Object v = w.getValue() == null ? null : w.getValue().value().value();
                    sb.append(i == 0 ? " " : ", ").append(w.getNodeId().toParseableString()).append(" = ")
                            .append(v == null ? "null" : v.getClass().getSimpleName() + " " + v);
                }
                if (values.length > 10) sb.append(", …");
            }
            return sb.toString();
        }
        return name;
    }

    private static String describe(UaResponseMessageType response) {
        String name = response.getClass().getSimpleName();
        if (response instanceof WriteResponse) {
            StatusCode[] results = ((WriteResponse) response).getResults();
            StringBuilder sb = new StringBuilder(name).append(" —");
            if (results != null) {
                for (int i = 0; i < results.length && i < 10; i++) {
                    sb.append(i == 0 ? " " : ", ").append(statusName(results[i]));
                }
            }
            return sb.toString();
        }
        StatusCode result = response.getResponseHeader() == null ? null : response.getResponseHeader().getServiceResult();
        return result == null || result.isGood() ? name : name + " — " + statusName(result);
    }

    private static String responseName(UaRequestMessageType request) {
        return request.getClass().getSimpleName().replace("Request", "Response");
    }

    static String statusName(StatusCode code) {
        if (code == null) return "Good";
        return StatusCodes.lookup(code.value()).map(a -> a[0]).orElse(String.format("0x%08X", code.value()));
    }

    // ── 나머지는 그대로 넘긴다 ─────────────────────────────────────────

    @Override
    public List<EndpointDescription> getEndpointDescriptions() {
        return delegate.getEndpointDescriptions();
    }

    @Override
    public CertificateManager getCertificateManager() {
        return delegate.getCertificateManager();
    }

    @Override
    public EncodingContext getEncodingContext() {
        return delegate.getEncodingContext();
    }

    @Override
    public Long getNextSecureChannelId() {
        return delegate.getNextSecureChannelId();
    }

    @Override
    public Long getNextSecureChannelTokenId() {
        return delegate.getNextSecureChannelTokenId();
    }

    @Override
    public SecurityKeysListener getSecurityKeysListener() {
        return delegate.getSecurityKeysListener();
    }
}
