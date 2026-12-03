package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServer;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.OpcUaData;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerData;
import org.eclipse.milo.opcua.sdk.server.EndpointConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServer;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig;
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigLimits;
import org.eclipse.milo.opcua.sdk.server.util.HostnameUtil;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

/**
 * OPC UA 장비 하나. 다른 프로토콜처럼 {@link IOServer} 로 다룬다 — ServerData·잠금·시뮬레이션·에러·대시보드가 그대로 붙는다.
 * Netty 부트스트랩 대신 Milo 서버를 띄운다(docs/OPC_UA_SIMULATION_DESIGN.md §3).
 * <ul>
 *   <li>엔드포인트는 {@code opc.tcp://<host>:<port><endpointPath>} 하나, 보안 None·Anonymous(1단계, §11)</li>
 *   <li>host 가 0.0.0.0 이면 이 기계의 이름·IP 마다 광고 URL 을 하나씩 둔다. 클라이언트는 자기가 붙은 주소의 것만 받는다(§3.3)</li>
 *   <li>Simulation target 하나가 Variable 노드 하나다(§4.1). 노드 집합은 {@link OpcUaData#indexSimulations} 가 바뀔 때마다 맞춘다</li>
 *   <li>System Error 는 {@link CtsApplicationContext}·{@link CtsTransport} 가 건다(§7)</li>
 * </ul>
 */
public class OpcUaIOServer extends IOServer {

    /** 장비 설정 칸(§8). DeviceSettingsValidator ↔ cts-device-form.js 와 같은 이름 */
    public static final String ENDPOINT_PATH = "endpointPath";
    public static final String NAMESPACE_URI = "namespaceUri";
    public static final String MAX_SESSIONS = "maxSessions";
    public static final String HISTORY_SIZE = "historySize";

    public static final int DEFAULT_MAX_SESSIONS = 100;
    /** 노드당 이력 표본 수의 기본값. 표본 하나가 약 24바이트라 노드당 약 24 KB 다(§6.7) */
    public static final int DEFAULT_HISTORY_SIZE = 1000;

    static final String SELF_GROUP = "self";
    static final String MEMBER_GROUP = "member:";

    /**
     * 게이트웨이의 하위 장비 하나(docs/OPC_UA_SIMULATION_DESIGN.md §4.5·§6.5). 노드 값은 하위 장비의 ServerData 에서 읽고,
     * 여기에는 target 별 마지막 쓰기 시각(SourceTimestamp)과 이력만 둔다. 하위 장비의 변경 리스너가 채운다.
     */
    static final class MemberState {
        final int id;
        final int historySize;
        /** 화면용 이름·프로토콜. 노드를 다시 만들 때마다 바뀐다 */
        volatile String name;
        volatile String protocol;
        final Map<String, Long> writtenAt = new java.util.concurrent.ConcurrentHashMap<>();
        final Map<String, HistoryBuffer> history = new java.util.concurrent.ConcurrentHashMap<>();
        /** 지금 노드를 만든 target(하위 장비 프로토콜로 정규화). 리스너가 이 target 만 기록한다 */
        volatile Map<String, com.onionsoftware.mk119.commtestsuite.enums.DataType> targets = Collections.emptyMap();

        MemberState(int id, int historySize) {
            this.id = id;
            this.historySize = historySize;
        }

        long writtenAt(String target) {
            Long t = writtenAt.get(target);
            return t == null ? 0 : t;
        }

        HistoryBuffer history(String target) {
            return history.get(target);
        }

        void record(String target, Double value, long status) {
            long now = System.currentTimeMillis();
            writtenAt.put(target, now);
            if (historySize > 0 && value != null) {
                history.computeIfAbsent(target, k -> new HistoryBuffer(historySize)).add(now, value, status);
            }
        }
    }

    /** 하위 장비 id → 상태. 하위 장비 이름순으로 폴더를 만든다 */
    private final Map<Integer, MemberState> members = new java.util.concurrent.ConcurrentHashMap<>();

    private final OpcUaRuntime runtime;
    private final SimulationService simulationService;

    private OpcUaServer milo;
    /** 보안 묶음(§11). 인증서·신뢰 목록 폴더 감시를 들고 있어 멈출 때 닫는다 */
    private volatile OpcUaSecurity security;
    private volatile CtsTransport transport;
    private volatile CtsNamespace namespace;
    private volatile boolean started;
    /**
     * 시동(startMilo)이 끝났다(성공이든 실패든). 정지는 이것을 기다린다. 시동 중에 스레드를 interrupt 하면
     * Milo 의 bind 가 Netty 의 sync() 에서만 빠져나오고 바인딩은 공용 이벤트 루프에서 끝나, 아무도 닫지 않는
     * 리스닝 소켓이 앱을 다시 띄울 때까지 남았다(그 장비를 다시 켜면 Address already in use).
     */
    private final CountDownLatch startupDone = new CountDownLatch(1);
    private volatile boolean stopRequested;
    /** 시동·정지를 기다리는 최대 시간. 인증서 생성(~1초)과 Milo 시동(최대 10초)을 덮는다 */
    static final long STARTUP_WAIT_MS = 15_000;

    public OpcUaIOServer(Device device, OpcUaRuntime runtime, SimulationService simulationService) {
        super(device);
        this.runtime = runtime;
        this.simulationService = simulationService;
    }

    @Override
    public void run() {
        try {
            try {
                if (!stopRequested) startMilo();
            } finally {
                startupDone.countDown();
            }
            synchronized (this) {
                while (!isInterrupted() && !stopRequested) {
                    wait();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            String reason = transport != null && transport.getBindError() != null ? transport.getBindError() : describe(e);
            setBindError(reason);
            LoggerFactory.getLogger("io").error("Failed to start OPC UA server for device {}({}): {}",
                    getDevice().getName(), getDevice().getId(), reason, e);
        } finally {
            shutdownMilo();
        }
    }

    private void startMilo() throws Exception {
        Device device = getDevice();
        String host = device.getHost() == null || device.getHost().trim().isEmpty() ? "0.0.0.0" : device.getHost().trim();
        String path = endpointPathOf(device);

        Set<String> hostnames = advertisedHostnames(host);
        // 보안·사용자 인증·인증서(§11). None·Anonymous 면 인증서를 만들지 않는다
        OpcUaSecurity sec = OpcUaSecurity.of(device, runtime.pkiRoot(), hostnames);
        security = sec;
        Set<EndpointConfig> endpoints = new LinkedHashSet<>();
        for (String hostname : hostnames) {
            EndpointConfig.Builder b = EndpointConfig.newBuilder()
                    .setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
                    .setBindAddress(host)
                    .setBindPort(device.getPort())
                    .setHostname(hostname)
                    .setPath(path)
                    .setSecurityPolicy(sec.policy)
                    .setSecurityMode(sec.mode)
                    .addTokenPolicies(sec.tokenPolicy());
            if (sec.certificate != null) b.setCertificate(sec.certificate);
            endpoints.add(b.build());
        }
        int maxSessions = intSetting(device, MAX_SESSIONS, DEFAULT_MAX_SESSIONS);
        org.eclipse.milo.opcua.sdk.server.OpcUaServerConfigBuilder builder = OpcUaServerConfig.builder()
                .setApplicationUri(applicationUriOf(device))
                .setProductUri("urn:onionsoftware:cts")
                .setApplicationName(LocalizedText.english("CTS " + device.getName()))
                .setEndpoints(endpoints)
                .setIdentityValidator(sec.identityValidator())
                .setLimits(new OpcUaServerConfigLimits() {
                    @Override
                    public UInteger getMaxSessions() {
                        return uint(maxSessions);
                    }
                });
        if (sec.certificateManager != null) builder.setCertificateManager(sec.certificateManager);
        OpcUaServerConfig config = builder.build();

        runtime.beforeStart();
        milo = new OpcUaServer(config, profile -> transport = new CtsTransport(this));
        namespace = new CtsNamespace(milo, namespaceUriOf(device), device.getName());
        namespace.startup();
        OpcUaData data = (OpcUaData) getServerData();
        if (data != null) data.setNodeListener(this::onOwnSimulations);
        // 하위 장비 노드(게이트웨이). 노드는 서버가 뜨기 전에 만들어 두고 뜰 때 붙는다
        runtime.loadMembers(this);

        milo.startup().get(10, TimeUnit.SECONDS);
        started = true;
        setBindError(null);
        runtime.started(this);
        LoggerFactory.getLogger("io").info("OPC UA server started for device {}({}): {}", device.getName(), device.getId(),
                milo.getConfig().getEndpoints().stream().map(EndpointConfig::getEndpointUrl).distinct().toArray());
    }

    /** 자기 노드를 Simulation 목록에 맞춘다. OpcUaData 의 색인이 바뀔 때마다 불린다 */
    private void onOwnSimulations(List<Simulation> simulations) {
        CtsNamespace ns = namespace;
        OpcUaData data = (OpcUaData) getServerData();
        if (ns == null || data == null) return;
        List<CtsNamespace.NodeSpec> specs = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Simulation s : simulations) {
            OpcUaNodeIds.Parsed p = OpcUaNodeIds.parse(s.getTarget());
            if (p.error != null) continue;
            String target = p.canonical();
            if (!seen.add(target)) continue;          // 같은 노드에 Simulation 이 여럿이면 앞의 것(색인과 같다)
            specs.add(new CtsNamespace.NodeSpec(target, CtsNamespace.folderPathOf(p), CtsNamespace.browseNameOf(p),
                    new OwnNodeBinding(this, data, s, target, simulationService)));
        }
        ns.apply(SELF_GROUP, specs);
    }

    // ── 하위 장비(게이트웨이) ─────────────────────────────────────────

    /**
     * 하위 장비 하나의 노드를 그 장비의 Simulation 에 맞춘다. 같은 target 에 Simulation 이 여럿이면 id 가 작은 것이 정한다.
     * enabled 여부와 상관없이 등록된 Simulation 은 모두 노드가 된다 — 장비의 주소는 시뮬레이션이 꺼져도 있다(§4.5).
     */
    void applyMember(Device member, List<Simulation> simulations) {
        CtsNamespace ns = namespace;
        if (ns == null || member == null || member.getId() == null) return;
        MemberState state = members.computeIfAbsent(member.getId(),
                id -> new MemberState(id, OpcUaIOServer.historySizeOf(getDevice())));
        List<Simulation> sorted = new ArrayList<>(simulations == null ? Collections.emptyList() : simulations);
        sorted.sort(java.util.Comparator.comparing(s -> s.getId() == null ? Integer.MAX_VALUE : s.getId()));
        List<CtsNamespace.NodeSpec> specs = new ArrayList<>();
        Map<String, com.onionsoftware.mk119.commtestsuite.enums.DataType> targets = new java.util.LinkedHashMap<>();
        for (Simulation s : sorted) {
            if (s.getTarget() == null) continue;
            String t = com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataCells.canonical(member.getProtocol(), s.getTarget());
            if (t == null || t.isEmpty() || targets.containsKey(t)) continue;
            targets.put(t, s.getPolicies() == null || s.getPolicies().isEmpty() ? null : s.getPolicies().get(0).getData_type());
            specs.add(new CtsNamespace.NodeSpec("ns=2;s=" + member.getName() + "." + t,
                    Collections.singletonList(member.getName()), t,
                    new MemberNodeBinding(this, runtime, state, member, s, t, simulationService)));
        }
        state.targets = targets;
        state.name = member.getName();
        state.protocol = member.getProtocol() == null ? null : member.getProtocol().name();
        ns.apply(MEMBER_GROUP + member.getId(), specs);
    }

    /** 하위 장비의 노드를 모두 뺀다(하위 장비 목록에서 빠졌을 때) */
    void removeMember(int memberId) {
        members.remove(memberId);
        CtsNamespace ns = namespace;
        if (ns != null) ns.remove(MEMBER_GROUP + memberId);
    }

    /** 하위 장비 값이 바뀌었다. 그 target 의 SourceTimestamp·이력을 남긴다 */
    void recordMemberWrite(int memberId, String target, ServerData memberData) {
        MemberState state = members.get(memberId);
        if (state == null || target == null) return;
        if (!state.targets.containsKey(target)) return;
        Double v = memberData == null ? null : memberData.readTyped(target, state.targets.get(target));
        state.record(target, v, 0);
    }

    /**
     * ServerData 화면의 하위 장비 목록(§9). 이름순. status 는 Running·Stopped·System error·Deleted
     */
    public List<Map<String, Object>> memberSummary() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MemberState m : members.values()) {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("id", m.id);
            row.put("name", m.name);
            row.put("protocol", m.protocol);
            row.put("nodes", m.targets.size());
            IOServer s = runtime.serverOf(m.id);
            String status = runtime.isDeleted(m.id) ? "Deleted"
                    : s == null || s.getBindError() != null ? "Stopped"
                    : s.getActiveSystemError() != null ? "System error" : "Running";
            row.put("status", status);
            out.add(row);
        }
        out.sort(java.util.Comparator.comparing(r -> String.valueOf(r.get("name"))));
        return out;
    }

    /** 이 게이트웨이가 품은 하위 장비 id */
    public Set<Integer> memberIds() {
        return new java.util.HashSet<>(members.keySet());
    }

    private synchronized void shutdownMilo() {
        OpcUaServer m = milo;
        milo = null;
        boolean wasStarted = started;
        started = false;
        ServerData data = getServerData();
        if (data instanceof OpcUaData) ((OpcUaData) data).setNodeListener(null);
        if (m != null) {
            try {
                m.shutdown().get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                LoggerFactory.getLogger("io").warn("OPC UA server for device {} did not shut down cleanly.", getDevice().getName(), e);
            }
        }
        if (transport != null) transport.releaseHeld();
        OpcUaSecurity sec = security;
        security = null;
        if (sec != null) sec.close();
        runtime.stopped(this);
        if (wasStarted) {
            LoggerFactory.getLogger("io").info("OPC UA server stopped for device {}({}).", getDevice().getName(), getDevice().getId());
        }
    }

    /**
     * 멈춘다. 요청한 쪽(화면·REST)과 동기다 — 돌아오면 포트가 비어 있고 인증서 폴더도 더는 쓰이지 않는다.
     * 그래야 같은 장비를 곧바로 다시 띄울 때(설정 저장·켜고 끄기) 새 서버가 bind 할 수 있고, 삭제가 인증서 폴더를 지울 수 있다.
     * <ol>
     *   <li>시동 중이면 끝날 때까지 기다린다. 시동 중에 interrupt 하지 않는다(위 startupDone 참고)</li>
     *   <li>Milo 를 내리고 스레드를 깨운 뒤 스레드가 끝나기를 기다린다</li>
     * </ol>
     */
    @Override
    public void stopServer() {
        stopRequested = true;
        boolean other = Thread.currentThread() != this && getState() != State.NEW;
        if (other) awaitStartup();
        shutdownMilo();
        super.stopServer();
        if (other) {
            try {
                join(STARTUP_WAIT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 띄우는 쪽(IOServerInstances)이 부른다. 돌아오면 포트가 열렸거나 bind error 가 정해져 있다 */
    @Override
    public void awaitStarted() {
        if (Thread.currentThread() != this && getState() != State.NEW) awaitStartup();
    }

    private void awaitStartup() {
        try {
            if (!startupDone.await(STARTUP_WAIT_MS, TimeUnit.MILLISECONDS)) {
                LoggerFactory.getLogger("io").warn("OPC UA server for device {} is still starting after {} ms.",
                        getDevice().getName(), STARTUP_WAIT_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── IOServer 의 전송 계층 자리(§3.2) ───────────────────────────────

    @Override
    public boolean isListening() {
        CtsTransport t = transport;
        return started && t != null && t.isBound();
    }

    @Override
    public Map<InetSocketAddress, Long> getSessions() {
        CtsTransport t = transport;
        return t == null ? Collections.emptyMap() : t.getClients();
    }

    @Override
    protected void unbindPort() {
        CtsTransport t = transport;
        if (t == null) return;
        t.unbind();
        LoggerFactory.getLogger("io").info("Port unbound for device {}({}) - DISCONNECT error active.", getDevice().getName(), getDevice().getId());
    }

    @Override
    protected void rebindPort() {
        CtsTransport t = transport;
        if (t == null || !started) return;
        try {
            t.rebind();
            setBindError(null);
            LoggerFactory.getLogger("io").info("Port rebound for device {}({}) - DISCONNECT error resolved.", getDevice().getName(), getDevice().getId());
        } catch (Exception e) {
            setBindError(describe(e));
            LoggerFactory.getLogger("io").error("Failed to rebind port for device {}({}).", getDevice().getName(), getDevice().getId(), e);
        }
    }

    /** 에러가 풀리면 DISCARD·GARBAGE 로 붙잡아 둔 응답을 정리한다(§7.2) */
    @Override
    public synchronized void deactivateSystemError() {
        super.deactivateSystemError();
        CtsTransport t = transport;
        if (t != null) t.releaseHeld();
    }

    // ── 접근 ─────────────────────────────────────────────────────────

    public CtsNamespace getNamespace() {
        return namespace;
    }

    public CtsTransport getTransport() {
        return transport;
    }

    public OpcUaServer getMilo() {
        return milo;
    }

    public boolean isStarted() {
        return started;
    }

    // ── 설정 ─────────────────────────────────────────────────────────

    /** 서버 applicationUri. 칸 없이 장비 이름으로 정한다. namespace URI 와 같으면 노드가 ns=1 로 간다(§2.5) */
    public static String applicationUriOf(Device device) {
        return "urn:onionsoftware:cts:server:" + device.getName();
    }

    public static String namespaceUriOf(Device device) {
        String v = stringSetting(device, NAMESPACE_URI);
        return v != null ? v : "urn:onionsoftware:cts:" + device.getName();
    }

    public static String endpointPathOf(Device device) {
        String v = stringSetting(device, ENDPOINT_PATH);
        return v != null ? v : "/";
    }

    public static int historySizeOf(Device device) {
        return intSetting(device, HISTORY_SIZE, DEFAULT_HISTORY_SIZE);
    }

    /** 광고할 hostname. 특정 IP 면 그것 하나, 0.0.0.0 이면 이 기계의 이름·IP 전부(§3.3) */
    public static Set<String> advertisedHostnames(String bindHost) {
        if (!"0.0.0.0".equals(bindHost)) return Collections.singleton(bindHost);
        Set<String> out = new LinkedHashSet<>();
        out.add(HostnameUtil.getHostname());
        // 같은 PC 의 클라이언트가 localhost 로 붙어도 인증서 SAN 과 맞게 둔다
        out.add("localhost");
        out.addAll(HostnameUtil.getHostnames("0.0.0.0", true, false));
        return out;
    }

    private static String stringSetting(Device device, String key) {
        Map<Object, Object> settings = device.getCommunicationSettings();
        Object v = settings == null ? null : settings.get(key);
        if (v == null) return null;
        String s = v.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static int intSetting(Device device, String key, int fallback) {
        String s = stringSetting(device, key);
        if (s == null) return fallback;
        try {
            return (int) Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
