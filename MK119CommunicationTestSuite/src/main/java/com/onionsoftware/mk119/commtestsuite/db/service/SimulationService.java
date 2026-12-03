package com.onionsoftware.mk119.commtestsuite.db.service;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.bean.SimulationPolicy;
import com.onionsoftware.mk119.commtestsuite.db.repository.SimulationRepository;
import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.io.bacnet.BACnetService;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.EthernetIPTypes;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerData;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataCells;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataChangeSource;
import com.onionsoftware.mk119.commtestsuite.simulation.GroupedSimulationJob;
import com.onionsoftware.mk119.commtestsuite.simulation.JitteredTrigger;
import com.onionsoftware.mk119.commtestsuite.simulation.SimulationJobFactory;
import com.onionsoftware.mk119.commtestsuite.simulation.SimulationTelemetry;
import lombok.RequiredArgsConstructor;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.PeriodicTrigger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import javax.annotation.PostConstruct;
import javax.persistence.EntityNotFoundException;

@Service
@RequiredArgsConstructor
public class SimulationService {
    private static final org.slf4j.Logger logger =
            org.slf4j.LoggerFactory.getLogger("simulation");

    private final SimulationRepository simulationRepository;
    private final ThreadPoolTaskScheduler threadPoolTaskScheduler;
    private final DeviceService deviceService;
    private final SimulationJobFactory simulationJobFactory;
    private final SimulationTelemetry simulationTelemetry;
    private final BACnetService bacnetService;
    /** stopOnControl 의 시간 정지를 ServerData lock 으로 걸기 위해 필요하다. */
    private final IOServerInstances ioServerInstances;

    /** 시뮬레이션을 지울 때 그것을 대상으로 한 값 에러를 함께 지운다. ErrorService → ErrorJobFactory → SimulationService 순환이라 lazy */
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private ErrorService errorService;

    /** 게이트웨이 노드 갱신(OPC UA 설계 §6.5). OpcUaRuntime → SimulationService 순환이라 lazy */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.onionsoftware.mk119.commtestsuite.io.opcua.OpcUaRuntime opcUaRuntime;

    /** Key: "deviceId_interval" (예: "5_3") */
    private final Map<String, GroupedSimulationJob> groupedJobs = new HashMap<>();
    /** Key: "deviceId_interval" */
    /** Key: "deviceId_interval" */
    private final Map<String, ScheduledFuture<?>> groupedSchedules = new HashMap<>();

    public List<Simulation> selectSimulationsByDeviceId(Integer id) {
        return simulationRepository.findSimulationsByDeviceId(id);
    }

    @PostConstruct
    public void init() {
        LoggerFactory.getLogger("simulation").info("ThreadPoolTaskScheduler pool size: {}", threadPoolTaskScheduler.getPoolSize());
    }

    /**
     * Simulation을 시작한다. 동일 Device+Interval 그룹이 있으면 해당 그룹에 추가하고,
     * 없으면 새 그룹을 생성하여 스케줄에 등록한다.
     */
    public void startSimulation(Device device, Simulation simulation) {
        // 일괄 작업 안이면 커밋 뒤에 시작한다(AfterCommit)
        AfterCommit.run(() -> doStartSimulation(device, simulation));
    }

    private void doStartSimulation(Device device, Simulation simulation) {
        if (simulation.getEnabled() != Simulation.ENABLED)
            return;

        String groupKey = GroupedSimulationJob.makeGroupKey(device.getId(), simulation.getInterval());

        synchronized (groupedJobs) {
            GroupedSimulationJob groupJob = groupedJobs.get(groupKey);
            if (groupJob != null) {
                // 중복 검사는 addSimulation 내부의 id 집합이 O(1) 로 처리한다.
                // 대량 적재 시 건당 로그를 남기면 수천 줄이 쌓이므로 DEBUG 로 낮춘다.
                if (groupJob.addSimulation(simulation)) {
                    logger.debug("Simulation {} added to existing group [{}]. Group size: {}",
                            simulation.getId(), groupKey, groupJob.size());
                }
            } else {
                // 새 그룹 생성 & 스케줄 등록
                groupJob = simulationJobFactory.create(device, simulation.getInterval());
                groupJob.addSimulation(simulation);
                groupedJobs.put(groupKey, groupJob);

                // 같은 주기의 그룹이 모두 같은 순간에 돌면 변경이 한 덩어리로 몰린다. 첫 실행만 흩는다.
                PeriodicTrigger trigger = JitteredTrigger.ofSeconds(simulation.getInterval());
                ScheduledFuture<?> future = threadPoolTaskScheduler.schedule(groupJob, trigger);
                groupedSchedules.put(groupKey, future);

                adjustPoolSize();

                LoggerFactory.getLogger("simulation").info("New simulation group [{}] created with simulation {}.", groupKey, simulation.getId());
            }
        }

        if (device.getProtocol() == Protocol.BACNET) {
            bacnetService.addSimulation(device.getId(), simulation);
        }
    }

    /**
     * Simulation을 중지한다. 그룹에서 해당 Simulation을 제거하고,
     * 그룹이 비면 스케줄을 취소하고 그룹을 제거한다.
     */
    public void stopSimulation(Simulation simulation) {
        AfterCommit.run(() -> doStopSimulation(simulation));
    }

    private void doStopSimulation(Simulation simulation) {
        synchronized (groupedJobs) {
            String targetKey = null;
            for (Map.Entry<String, GroupedSimulationJob> entry : groupedJobs.entrySet()) {
                if (entry.getValue().removeSimulation(simulation.getId())) {
                    targetKey = entry.getKey();
                    break;
                }
            }

            if (targetKey != null) {
                GroupedSimulationJob groupJob = groupedJobs.get(targetKey);
                simulationTelemetry.forget(groupJob.getDevice().getId(), simulation.getId());
                if (groupJob.isEmpty()) {
                    ScheduledFuture<?> future = groupedSchedules.remove(targetKey);
                    if (future != null) {
                        future.cancel(true);
                    }
                    groupedJobs.remove(targetKey);
                    adjustPoolSize();
                    LoggerFactory.getLogger("simulation").info("Simulation group [{}] removed (empty).", targetKey);
                } else {
                    LoggerFactory.getLogger("simulation").info("Simulation {} removed from group [{}]. Remaining: {}", simulation.getId(), targetKey, groupJob.size());
                }
            }
        }
    }

    /**
     * Simulation.stopOnControl 값에 따라 제어 수용 후속 조치를 적용한다.
     *   0        : 무동작
     *   N > 0    : N초 동안 해당 target 쓰기 보호 (ServerData lock)
     *   N < 0    : 영구 정지 (DB에 DISABLED 기록)
     * <p>
     * N > 0 은 Error 의 simulation_stop 과 같은 수단을 쓴다. 정지 중에는 값이 멈출 뿐 아니라
     * ACCUMULATE 누적과 SEQUENCE 위치도 나아가지 않는다.
     * N < 0 은 시간 정지가 아니라 시뮬레이션을 아예 끄는 별개 동작이라 그대로 둔다.
     */
    public void applyStopOnControl(Simulation simulation) {
        int stopOnControl = simulation.getStopOnControl();
        if (stopOnControl == 0) return;

        Device device = simulation.getDevice();
        if (stopOnControl < 0) {
            simulation.setEnabled(Simulation.DISABLED);
            updateSimulation(simulation);
            LoggerFactory.getLogger("simulation").info("Simulation {} permanently disabled by stopOnControl (device {}({}), target {}).", simulation.getId(), device.getName(), device.getId(), simulation.getTarget());
        } else {
            stopSimulationFor(device, simulation, stopOnControl, ServerDataChangeSource.PROTOCOL_WRITE);
            LoggerFactory.getLogger("simulation").info("Simulation {} stopped for {}s by stopOnControl (device {}({}), target {}).", simulation.getId(), stopOnControl, device.getName(), device.getId(), simulation.getTarget());
        }
    }

    /**
     * target 을 seconds 초 동안 쓰기 보호해 그 Simulation 을 멈춘다.
     * ServerData 가 없는 장비(DB 프로토콜)는 걸 대상이 없으므로 아무 일도 하지 않는다.
     *
     * @param authority 정지를 건 경로 (stopOnControl 은 PROTOCOL_WRITE, simulation_stop 은 ERROR_SIMULATION)
     */
    public void stopSimulationFor(Device device, Simulation simulation, int seconds,
                                  ServerDataChangeSource authority) {
        if (seconds <= 0) return;
        ioServerInstances.getServerInstance(device.getId()).ifPresent(server -> {
            ServerData serverData = server.getServerData();
            if (serverData == null) return;
            List<SimulationPolicy> policies = simulation.getPolicies();
            DataType dataType = (policies == null || policies.isEmpty())
                    ? null : policies.get(0).getData_type();
            serverData.stopSimulationFor(simulation.getTarget(), seconds, dataType, authority);
        });
    }

    public void insertSimulation(Simulation simulation) {
        Device device = deviceService.getDevice(simulation.getDevice().getId());
        normalizeTarget(simulation, device);
        simulationRepository.save(simulation);
        startSimulation(device, simulation);
        reindexDevice(device.getId());
    }

    /**
     * 대량 적재용. device 를 호출측이 이미 알고 있을 때 건당 재조회를 생략한다.
     * (batchInsert 가 simulation 수천 건을 넣을 때 SELECT 수천 회를 없앤다)
     */
    public void insertSimulation(Simulation simulation, Device device) {
        normalizeTarget(simulation, device);
        simulationRepository.save(simulation);
        startSimulation(device, simulation);
    }

    public Simulation selectSimulation(Integer id) {
        return simulationRepository.findById(id).orElseThrow(EntityNotFoundException::new);
    }

    /**
     * 장비의 ServerData 가 들고 있는 target -> Simulation 색인을 다시 만든다.
     * Simulation 이 바뀐 뒤에는 반드시 불러야 핸들러와 API 가 같은 것을 본다.
     * <p>
     * 건건이 부르지 않는다. 대량 적재는 한 건마다 색인을 다시 만들면 O(n^2) 이 되므로
     * 호출측이 루프를 끝낸 뒤 한 번만 부른다.
     */
    public void reindexDevice(Integer deviceId) {
        if (deviceId == null) return;
        // 커밋된 목록으로 다시 만들어야 하므로 일괄 작업 안이면 커밋 뒤에 한다
        AfterCommit.run(() -> doReindexDevice(deviceId));
    }

    private void doReindexDevice(Integer deviceId) {
        ioServerInstances.getServerInstance(deviceId).ifPresent(server -> {
            ServerData serverData = server.getServerData();
            if (serverData != null) {
                serverData.indexSimulations(selectSimulationsByDeviceId(deviceId));
            }
        });
        // 이 장비를 하위 장비로 둔 OPC UA 게이트웨이의 노드도 맞춘다. 장비가 꺼져 있어도 노드는 있다(OPC UA 설계 §6.5)
        if (opcUaRuntime != null) opcUaRuntime.onDeviceChanged(deviceId);
    }

    public void updateSimulation(Simulation simulation) {
        Device device = simulation.getDevice();
        stopSimulation(simulation);
        // 요청 본문의 device 는 보통 id 만 실려 와 protocol 을 모른다
        Device full = (device == null || device.getProtocol() != null || device.getId() == null)
                ? device : deviceService.getDevice(device.getId());
        normalizeTarget(simulation, full);

        Simulation updated = simulationRepository.save(simulation);

        // 다시 시작할 때도 프로토콜을 아는 장비를 넘긴다. 이 시뮬레이션 혼자였던 주기 그룹은 stop 으로 사라져
        // 새로 만들어지는데, id 만 있는 장비로 만들면 그 작업이 값을 쓰지 못하고 BACnet 등록도 빠졌다
        startSimulation(full, updated);
        reindexDevice(device == null ? null : device.getId());
    }

    public void deleteSimulation(Integer id) {
        Simulation simulation = selectSimulation(id);
        // 이 시뮬레이션을 대상으로 한 SIMULATION·STATUS 에러가 남으면 FK 가 삭제를 막는다
        errorService.deleteErrorsBySimulationId(id);
        simulationRepository.deleteById(id);
        stopSimulation(simulation);
        // 진행 상태는 stop 만으로는 지워지지 않는다 (update 시 리셋되면 안 되므로 의도적으로 분리됨)
        AfterCommit.run(() -> GroupedSimulationJob.resetProgress(id));
        reindexDevice(simulation.getDevice() == null ? null : simulation.getDevice().getId());
    }

    /**
     * 정책의 진행 상태(ACCUMULATE 누적값 / SEQUENCE 인덱스)를 버려 처음부터 다시 시작하게 한다.
     * stop/start 로는 지워지지 않으므로 (이름 변경 같은 단순 수정이 리셋하면 안 됨)
     * 기준값이 바뀐 경우와 사용자가 명시적으로 리셋한 경우에만 호출한다.
     */
    public void resetAccumulatedValue(Integer simulationId) {
        GroupedSimulationJob.resetProgress(simulationId);
    }

    public Boolean selectSimulationEnabled(Integer id) {
        return selectSimulation(id).getEnabled() == 1;
    }

    /**
     * 파생 삭제 쿼리는 엔티티를 하나씩 지우므로 트랜잭션이 있어야 한다. 부른 쪽의 트랜잭션에
     * 얹히고, 없으면 여기서 연다 — 호출부가 어디든 혼자 돌 수 있게 한다.
     */
    @Transactional
    public void deleteSimulationByDeviceId(Integer device_id) {
        stopDeviceSimulations(device_id);
        simulationRepository.deleteSimulationByDeviceId(device_id);
        reindexDevice(device_id);
    }

    /** 장비별로 돌고 있는 그룹의 주기(초) 목록, 짧은 것부터. 대시보드가 읽는다. */
    public Map<Integer, List<Integer>> groupIntervalsByDevice() {
        Map<Integer, List<Integer>> out = new HashMap<>();
        synchronized (groupedJobs) {
            for (GroupedSimulationJob job : groupedJobs.values()) {
                out.computeIfAbsent(job.getDevice().getId(), k -> new ArrayList<>()).add(job.getInterval());
            }
        }
        for (List<Integer> intervals : out.values()) Collections.sort(intervals);
        return out;
    }

    public void startDeviceSimulations(Device device) {
        List<Simulation> simulations = selectSimulationsByDeviceId(device.getId());
        for (Simulation simulation : simulations) {
            startSimulation(device, simulation);
        }
        reindexDevice(device.getId());
    }

    public void stopDeviceSimulations(Integer device_id) {
        List<Simulation> simulations = selectSimulationsByDeviceId(device_id);
        for (Simulation simulation : simulations) {
            stopSimulation(simulation);
        }
    }

    // ── 저장할 target 표기 ───────────────────────────────────────────────

    /**
     * 저장 전에 target 을 맞춘다. 숫자 번지의 앞자리 0 을 떼고({@link ServerDataCells#normalizeAddress}),
     * EtherNet/IP 예전 형식이면 태그 이름 + data_type 으로 옮긴다({@link #normalizeEthernetIp}).
     *
     * @return 바꿨으면 true
     */
    public static boolean normalizeTarget(Simulation simulation, Device device) {
        boolean changed = normalizeAddress(simulation, device);
        return normalizeEthernetIp(simulation, device) || changed;
    }

    /**
     * 숫자 번지의 앞자리 0 을 뗀다(3_000 → 3_0). 화면·lock·색인이 칸을 이름으로 찾으므로
     * 같은 번지는 한 가지 이름이어야 한다.
     *
     * @return 바꿨으면 true
     */
    public static boolean normalizeAddress(Simulation simulation, Device device) {
        if (simulation == null || device == null || simulation.getTarget() == null) return false;
        // OPC UA 는 NodeId 표기를 맞춘다(s=A → ns=2;s=A, docs/OPC_UA_SIMULATION_DESIGN.md §4.3)
        String after = device.getProtocol() == Protocol.OPC_UA
                ? ServerDataCells.canonical(Protocol.OPC_UA, simulation.getTarget())
                : ServerDataCells.normalizeAddress(device.getProtocol(), simulation.getTarget());
        if (after.equals(simulation.getTarget())) return false;
        simulation.setTarget(after);
        return true;
    }

    /**
     * 기동 시 한 번 부른다. 앞자리 0 이 붙은 번지로 저장된 Simulation 을 0 없는 표기로 고친다.
     * 장비가 뜨기 전에 불러야 색인이 처음부터 고친 이름으로 만들어진다.
     *
     * @return 고친 수
     */
    public int migrateAddressTargets() {
        int n = 0;
        for (Device device : deviceService.selectDevices()) {
            for (Simulation s : simulationRepository.findSimulationsByDeviceId(device.getId())) {
                String before = s.getTarget();
                if (!normalizeAddress(s, device)) continue;
                simulationRepository.save(s);
                n++;
                LoggerFactory.getLogger("simulation").info(
                        "Simulation {} on device {}({}) target {} -> {}",
                        s.getId(), device.getName(), device.getId(), before, s.getTarget());
            }
        }
        return n;
    }

    // ── EtherNet/IP 태그 ─────────────────────────────────────────────────

    /**
     * EtherNet/IP target 을 태그 이름으로 맞춘다. 예전 형식({@code REAL@TAG1})이면 접두어를 떼고,
     * 그 접두어가 뜻하던 CIP 타입이 그대로 나가도록 정책의 data_type 을 바꾼다
     * ({@link EthernetIPTypes#dataTypeForLegacyPrefix}). 다른 프로토콜은 건드리지 않는다.
     *
     * @return 바꿨으면 true
     */
    public static boolean normalizeEthernetIp(Simulation simulation, Device device) {
        if (simulation == null || device == null || device.getProtocol() != Protocol.ETHERNET_IP) return false;
        String prefix = EthernetIPTypes.legacyPrefixOf(simulation.getTarget());
        if (prefix == null) return false;
        simulation.setTarget(EthernetIPTypes.tagOf(simulation.getTarget()));
        if (simulation.getPolicies() != null) {
            for (SimulationPolicy p : simulation.getPolicies()) {
                if (p != null) p.setData_type(EthernetIPTypes.dataTypeForLegacyPrefix(prefix));
            }
        }
        return true;
    }

    /**
     * 같은 장비에 같은 태그의 Simulation 이 이미 있는지. 실제 PLC 처럼 태그 하나는 하나만 둔다 —
     * 태그 하나가 타입 하나이기 때문이다. EtherNet/IP 가 아니면 보지 않는다.
     *
     * @return 이미 있으면 오류 메시지, 아니면 null
     */
    /**
     * 같은 장비에 같은 이름의 Simulation 이 있는지. DB 의 (name, device_id) UNIQUE 는 두 DB 모두 대소문자를 가리지 않으므로
     * 여기서도 가리지 않는다. 검사하지 않으면 저장이 DB 오류로 실패하고, 편집기는 알림 없이 목록으로 돌아갔다.
     */
    public String duplicateNameError(Simulation simulation, Device device) {
        if (simulation == null || device == null || simulation.getName() == null) return null;
        String name = simulation.getName().trim();
        for (Simulation other : selectSimulationsByDeviceId(device.getId())) {
            if (simulation.getId() != null && simulation.getId().equals(other.getId())) continue;
            if (other.getName() != null && other.getName().trim().equalsIgnoreCase(name)) {
                return "Simulation name \"" + simulation.getName() + "\" is already used on this device.";
            }
        }
        return null;
    }

    public String duplicateTagError(Simulation simulation, Device device) {
        if (simulation == null || device == null || !ServerDataCells.SINGLE_TYPE_TARGETS.contains(device.getProtocol())) return null;
        Protocol p = device.getProtocol();
        String tag = ServerDataCells.canonical(p, simulation.getTarget());
        for (Simulation other : selectSimulationsByDeviceId(device.getId())) {
            if (simulation.getId() != null && simulation.getId().equals(other.getId())) continue;
            if (tag != null && tag.equals(ServerDataCells.canonical(p, other.getTarget()))) {
                // OPC UA 노드도 노드 하나가 타입 하나다(docs/OPC_UA_SIMULATION_DESIGN.md §10.1)
                return p == Protocol.OPC_UA
                        ? "Node \"" + tag + "\" is already used by simulation \"" + other.getName()
                                + "\" on this device. A node has one data type, so it can be registered once."
                        : "Tag \"" + tag + "\" is already used by simulation \"" + other.getName()
                                + "\" on this device. A tag has one data type, so it can be registered once.";
            }
        }
        return null;
    }

    /**
     * 기동 시 한 번 부른다. 예전 형식으로 저장된 EtherNet/IP Simulation 을 태그 이름 + data_type 으로 옮긴다.
     * 장비가 뜨기 전에 불러야 색인이 처음부터 태그 이름으로 만들어진다.
     *
     * @return 옮긴 수
     */
    public int migrateEthernetIpTargets() {
        int n = 0;
        for (Device device : deviceService.selectDevices()) {
            if (device.getProtocol() != Protocol.ETHERNET_IP) continue;
            Set<String> tags = new HashSet<>();
            for (Simulation s : simulationRepository.findSimulationsByDeviceId(device.getId())) {
                String before = s.getTarget();
                String typesBefore = dataTypesOf(s);
                if (normalizeEthernetIp(s, device)) {
                    simulationRepository.save(s);
                    n++;
                    LoggerFactory.getLogger("simulation").info(
                            "EtherNet/IP simulation {} on device {}({}) migrated: target {} -> {}, data_type {} -> {}",
                            s.getId(), device.getName(), device.getId(), before, s.getTarget(), typesBefore, dataTypesOf(s));
                }
                if (!tags.add(s.getTarget())) {
                    LoggerFactory.getLogger("simulation").warn(
                            "EtherNet/IP device {}({}) has more than one simulation for tag {}. Only the first is used; remove the others.",
                            device.getName(), device.getId(), s.getTarget());
                }
            }
        }
        return n;
    }

    private static String dataTypesOf(Simulation s) {
        if (s.getPolicies() == null) return "[]";
        List<String> out = new ArrayList<>();
        for (SimulationPolicy p : s.getPolicies()) out.add(p == null || p.getData_type() == null ? null : p.getData_type().name());
        return out.toString();
    }

    public void copySimulations(Integer copyTo, Integer device_id) {
        List<Simulation> orig = simulationRepository.findSimulationsByDeviceId(device_id);
        Device device = deviceService.selectDevice(copyTo);
        for (Simulation s : orig) {
            Simulation simulation = s.clone();
            simulation.setDevice(device);
            normalizeTarget(simulation, device);
            simulationRepository.save(simulation);
            if (simulation.getEnabled() == Simulation.ENABLED) {
                startSimulation(device, simulation);
            }
        }
        reindexDevice(copyTo);
    }

    /**
     * 현재 활성 그룹 스케줄 수에 맞춰 풀 사이즈를 동적으로 조정한다.
     * 최소 풀 사이즈는 5, 최대는 활성 그룹 수 + 여유분(2)으로 설정한다.
     */
    private void adjustPoolSize() {
        int activeGroups = groupedSchedules.size();
        int newPoolSize = Math.max(5, activeGroups + 2);
        int currentPoolSize = threadPoolTaskScheduler.getPoolSize();
        if (newPoolSize != currentPoolSize) {
            threadPoolTaskScheduler.setPoolSize(newPoolSize);
            LoggerFactory.getLogger("simulation").info("ThreadPool size adjusted: {} -> {} (active groups: {})", currentPoolSize, newPoolSize, activeGroups);
        }
    }
}
