package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.OpcUaGatewayMember;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.repository.DeviceRepository;
import com.onionsoftware.mk119.commtestsuite.db.repository.OpcUaGatewayMemberRepository;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServer;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataEvent;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataListener;
import org.eclipse.milo.opcua.stack.core.Stack;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * OPC UA 장비 전체가 나눠 쓰는 것. Milo 의 공유 풀과 JVM 하나에 하나뿐인 설정을 맡는다(docs/OPC_UA_SIMULATION_DESIGN.md §3.1).
 * <ul>
 *   <li>접속 빈도 제한(RateLimitingHandler)을 끈다. 기본값은 원격 IP 하나당 초당 4회라 MK119 한 대가 장비 수십 개에 한꺼번에 붙으면 막힌다(§2.5)</li>
 *   <li>첫 장비를 띄우기 전에 Milo 의 NonceUtil 스레드 오류가 무해하다는 안내를 한 번 남긴다(§2.4)</li>
 *   <li>앱이 끝날 때 모든 OPC UA 장비를 멈춘 뒤 공유 풀을 닫는다. 장비 하나를 멈출 때 닫으면 다른 장비가 죽는다</li>
 *   <li>게이트웨이(§4.5·§6.5·§8.2): 하위 장비 목록을 읽어 노드를 만들고, 하위 장비의 Simulation·이름이 바뀌거나 장비가 지워지면 알린다.
 *       하위 장비 서버는 읽을 때마다 찾는다. 패킷 경로에서 DB 를 보지 않는다 — DB 는 노드를 만들 때만 본다</li>
 * </ul>
 */
@Component
public class OpcUaRuntime {

    private final AtomicBoolean announced = new AtomicBoolean();
    /** 떠 있는 OPC UA 장비(장비 id → 서버) */
    private final Map<Integer, OpcUaIOServer> servers = new ConcurrentHashMap<>();
    /** 앱이 떠 있는 동안 지워진 장비. 게이트웨이의 그 장비 노드는 남아 Bad_ConfigurationError 를 낸다(§8.2) */
    private final Set<Integer> deleted = ConcurrentHashMap.newKeySet();
    /** 변경 리스너를 붙인 하위 장비 서버. 하위 장비가 다시 뜨면 새 서버에 다시 붙인다 */
    private final Set<IOServer> listened = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    // Spring 밖(단위 시험)에서는 비어 있다. 그때는 하위 장비를 읽지 않는다
    @Autowired(required = false)
    @Lazy
    private OpcUaGatewayMemberRepository memberRepository;
    @Autowired(required = false)
    @Lazy
    private DeviceRepository deviceRepository;
    @Autowired(required = false)
    @Lazy
    private SimulationService simulationService;
    @Autowired(required = false)
    @Lazy
    private IOServerInstances ioServerInstances;
    /** 장비 인증서 폴더(§11). 작업 디렉터리(모듈) 아래 pki/opcua — logs/ 와 같은 자리다. 시험은 임시 폴더로 바꾼다 */
    private volatile java.nio.file.Path pkiRoot = java.nio.file.Paths.get("pki", "opcua").toAbsolutePath();

    public java.nio.file.Path pkiRoot() {
        return pkiRoot;
    }

    public void setPkiRoot(java.nio.file.Path pkiRoot) {
        this.pkiRoot = pkiRoot;
    }

    /** 저장된 장비 인증서(공개 인증서). 없으면 null. REST 내려받기가 쓴다 */
    public java.security.cert.X509Certificate deviceCertificate(int deviceId) throws Exception {
        return OpcUaSecurity.storedCertificate(pkiRoot, deviceId);
    }

    /** 시험용: 장비 id → 서버. 없으면 IOServerInstances 를 본다 */
    private volatile Function<Integer, IOServer> serverLookup;

    @PostConstruct
    public void init() {
        // RateLimitingHandler 는 처음 쓰일 때 이 값을 읽는다. 첫 서버보다 먼저 둔다
        Stack.ConnectionLimits.RATE_LIMIT_ENABLED = false;
    }

    /** 장비 서버가 Milo 를 띄우기 직전에 부른다 */
    void beforeStart() {
        if (announced.compareAndSet(false, true)) {
            LoggerFactory.getLogger("io").info("Starting the first OPC UA device. The console may show one "
                    + "NoSuchMethodError from thread \"milo-nonce-util-secure-random\"; it is harmless with slf4j 1.7 "
                    + "and does not affect OPC UA sessions (docs/OPC_UA_SIMULATION_DESIGN.md §2.4).");
        }
    }

    void started(OpcUaIOServer server) {
        servers.put(server.getDevice().getId(), server);
    }

    void stopped(OpcUaIOServer server) {
        servers.remove(server.getDevice().getId(), server);
    }

    /** 떠 있는 OPC UA 장비 */
    public List<OpcUaIOServer> runningServers() {
        return new ArrayList<>(servers.values());
    }

    // ── 게이트웨이 ─────────────────────────────────────────────────────

    /** 장비 id 의 서버(꺼졌으면 null). BACnet 도 IOServerInstances 에 있다 */
    public IOServer serverOf(int deviceId) {
        Function<Integer, IOServer> f = serverLookup;
        if (f != null) return f.apply(deviceId);
        return ioServerInstances == null ? null : ioServerInstances.getServerInstance(deviceId).orElse(null);
    }

    public void setServerLookup(Function<Integer, IOServer> lookup) {
        this.serverLookup = lookup;
    }

    public boolean isDeleted(int deviceId) {
        return deleted.contains(deviceId);
    }

    /**
     * 게이트웨이가 뜰 때 하위 장비 노드를 만든다. 없는 장비는 WARN 한 줄을 남기고 노드를 만들지 않는다 —
     * 지운 뒤 게이트웨이를 다시 띄우면 노드를 만들 근거(Simulation)가 없다(Bad_NodeIdUnknown, §8.2).
     */
    void loadMembers(OpcUaIOServer gateway) {
        if (memberRepository == null || deviceRepository == null || simulationService == null) return;
        Device gw = gateway.getDevice();
        List<Device> found = new ArrayList<>();
        for (OpcUaGatewayMember row : memberRepository.findByGatewayIdOrderByIdAsc(gw.getId())) {
            Device d = deviceRepository.findById(row.getMemberId()).orElse(null);
            if (d == null) {
                LoggerFactory.getLogger("io").warn("Gateway {}: member device {} does not exist.", gw.getName(), row.getMemberId());
                continue;
            }
            found.add(d);
        }
        found.sort(Comparator.comparing(d -> d.getName() == null ? "" : d.getName()));   // Browse 폴더는 이름순
        for (Device d : found) {
            loadMember(gateway, d, simulationService.selectSimulationsByDeviceId(d.getId()));
            IOServer running = serverOf(d.getId());
            if (running != null) listen(running);
        }
    }

    /** 하위 장비 하나의 노드를 만든다. 시험도 이 길로 붙인다 */
    public void loadMember(OpcUaIOServer gateway, Device member, List<Simulation> simulations) {
        gateway.applyMember(member, simulations);
        IOServer running = serverOf(member.getId());
        if (running != null) listen(running);
    }

    /** 이 장비를 품은 떠 있는 게이트웨이 */
    private List<OpcUaIOServer> gatewaysOf(int memberId) {
        List<OpcUaIOServer> out = new ArrayList<>();
        for (OpcUaIOServer s : servers.values()) if (s.memberIds().contains(memberId)) out.add(s);
        return out;
    }

    /** 장비 서버가 새로 떴다(IOServerInstances). 게이트웨이의 하위 장비면 변경 리스너를 붙인다 */
    public void onServerStarted(IOServer server) {
        if (server == null || server.getDevice() == null || server.getDevice().getId() == null) return;
        if (!gatewaysOf(server.getDevice().getId()).isEmpty()) listen(server);
    }

    /**
     * 장비의 Simulation 이 바뀌었거나 장비 설정(이름 포함)이 바뀌었다. 그 장비를 품은 게이트웨이마다 하위 폴더를 다시 만든다.
     * SimulationService.reindexDevice·DeviceService.updateDevice 가 부른다.
     */
    public void onDeviceChanged(int deviceId) {
        if (deleted.contains(deviceId) || deviceRepository == null || simulationService == null) return;
        List<OpcUaIOServer> gateways = gatewaysOf(deviceId);
        if (gateways.isEmpty()) return;
        Device d = deviceRepository.findById(deviceId).orElse(null);
        if (d == null) return;
        List<Simulation> sims = simulationService.selectSimulationsByDeviceId(deviceId);
        for (OpcUaIOServer gw : gateways) loadMember(gw, d, sims);
    }

    /**
     * 장비를 지운다. 게이트웨이의 그 장비 노드는 남고 Bad_ConfigurationError 를 낸다(§8.2).
     * Simulation 을 지우기 전에 불러야 한다 — 그 뒤의 reindex 가 노드를 지우지 않게 먼저 표시한다.
     */
    public void onDeviceDeleted(int deviceId) {
        deleted.add(deviceId);
        if (!gatewaysOf(deviceId).isEmpty()) {
            LoggerFactory.getLogger("io").info("Device {} was deleted. Its nodes on OPC UA gateway(s) now report Bad_ConfigurationError.", deviceId);
        }
    }

    /**
     * 지운 장비의 인증서·신뢰 목록(§11)을 지운다. 장비 id 는 다시 쓰이지 않으므로 남겨 둘 까닭이 없다.
     * 장비를 멈춘 뒤에 부른다 — 시동 중인 서버가 그 폴더에 키 저장소를 쓰는 동안 지우면 시동이 NoSuchFileException 으로 실패했다.
     */
    public void deleteCertificates(int deviceId) {
        java.nio.file.Path dir = pkiRoot.resolve(String.valueOf(deviceId));
        if (java.nio.file.Files.isDirectory(dir)) {
            try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            } catch (java.io.IOException e) {
                LoggerFactory.getLogger("io").warn("Could not delete OPC UA certificates of device {} ({}).", deviceId, dir, e);
            }
        }
    }

    private void listen(IOServer member) {
        if (!listened.add(member)) return;
        int memberId = member.getDevice().getId();
        member.addServerDataListener(new ServerDataListener() {
            @Override
            public void onServerDataChanged(ServerDataEvent event) {
                for (OpcUaIOServer gw : gatewaysOf(memberId)) {
                    gw.recordMemberWrite(memberId, event.getTarget(), member.getServerData());
                }
            }
        });
    }

    @PreDestroy
    public void shutdown() {
        for (OpcUaIOServer s : runningServers()) {
            try {
                s.stopServer();
            } catch (Exception e) {
                LoggerFactory.getLogger("io").warn("Failed to stop OPC UA device {}.", s.getDevice().getName(), e);
            }
        }
        try {
            Stack.releaseSharedResources();
        } catch (Exception e) {
            LoggerFactory.getLogger("io").warn("Failed to release OPC UA shared resources.", e);
        }
    }
}
