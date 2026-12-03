package com.onionsoftware.mk119.commtestsuite.db.service;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.repository.DeviceRepository;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.io.bacnet.BACnetService;
import com.onionsoftware.mk119.commtestsuite.io.db.DBClientDevice;
import com.onionsoftware.mk119.commtestsuite.io.db.DBDeviceService;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import com.onionsoftware.mk119.commtestsuite.testplan.TestPlanScheduler;
import org.springframework.transaction.annotation.Transactional;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.persistence.EntityNotFoundException;
import java.sql.SQLException;
import java.util.List;

@Service
@Getter
@RequiredArgsConstructor
public class DeviceService {
    private final IOServerInstances ioServerInstances;
    @Autowired
    @Lazy
    private SimulationService simulationService;
    @Autowired
    @Lazy
    private ErrorService errorService;
    // TestPlanScheduler → TestPlanRunner → DeviceService 로 도는 순환을 @Lazy 로 끊는다
    @Autowired
    @Lazy
    private TestPlanService testPlanService;
    @Autowired
    @Lazy
    private TestPlanScheduler testPlanScheduler;
    private final DBDeviceService dbDeviceService;
    private final BACnetService bacnetService;
    private final Logger logger = LoggerFactory.getLogger("agent");
    private final DeviceRepository deviceRepository;
    /** OPC UA 게이트웨이의 하위 장비(docs/OPC_UA_SIMULATION_DESIGN.md §8.2). 외래키가 없는 테이블이다 */
    @Autowired
    @Lazy
    private com.onionsoftware.mk119.commtestsuite.db.repository.OpcUaGatewayMemberRepository gatewayMemberRepository;
    @Autowired
    @Lazy
    private com.onionsoftware.mk119.commtestsuite.io.opcua.OpcUaRuntime opcUaRuntime;

    @PostConstruct
    public void init() {
    }

    public List<Device> selectDevices() {
        return deviceRepository.findAll();
    }

    public List<Device> selectDevicesByGroupId(Integer group_id) {
        return deviceRepository.findDevicesByGroupId(group_id);
    }

    public Device selectDevice(Integer id) {
        return deviceRepository.findById(id).orElseThrow(EntityNotFoundException::new);
    }

    public Device getDevice(Integer id) {
        return deviceRepository.getDeviceById(id);
    }

    public void insertDevice(Device device) {
        Device inserted = deviceRepository.save(device);
        saveGatewayMembers(inserted, device.getMemberIds());
        startDevice(inserted);
    }

    /**
     * 게이트웨이의 하위 장비 목록을 통째로 바꾼다. memberIds 가 null 이면 건드리지 않는다(목록을 보내지 않은 요청).
     * OPC UA 가 아닌 장비는 남은 행을 지운다(프로토콜을 바꾼 경우). 장비를 띄우기 전에 불러야 게이트웨이가 새 목록을 읽는다.
     */
    private void saveGatewayMembers(Device device, List<Integer> memberIds) {
        if (device == null || device.getId() == null) return;
        boolean gateway = device.getProtocol() == Protocol.OPC_UA;
        if (memberIds == null && gateway) return;
        gatewayMemberRepository.deleteByGatewayId(device.getId());
        if (!gateway || memberIds == null) return;
        java.util.Set<Integer> seen = new java.util.LinkedHashSet<>(memberIds);
        for (Integer id : seen) {
            if (id != null) gatewayMemberRepository.save(new com.onionsoftware.mk119.commtestsuite.db.bean.OpcUaGatewayMember(device.getId(), id));
        }
    }

    /** 게이트웨이의 하위 장비 id(저장된 순서) */
    public List<Integer> gatewayMemberIds(Integer gatewayId) {
        List<Integer> out = new java.util.ArrayList<>();
        for (com.onionsoftware.mk119.commtestsuite.db.bean.OpcUaGatewayMember m : gatewayMemberRepository.findByGatewayIdOrderByIdAsc(gatewayId)) {
            out.add(m.getMemberId());
        }
        return out;
    }

    /** 이 장비를 하위 장비로 둔 게이트웨이 id */
    public List<Integer> gatewaysOfMember(Integer memberId) {
        List<Integer> out = new java.util.ArrayList<>();
        for (com.onionsoftware.mk119.commtestsuite.db.bean.OpcUaGatewayMember m : gatewayMemberRepository.findByMemberId(memberId)) {
            out.add(m.getGatewayId());
        }
        return out;
    }

    /**
     * 디바이스와 딸린 것을 함께 지운다 — 시뮬레이션, 에러 시뮬레이션, 그리고 Test Plan 의 해당
     * Action. 남겨 두면 참조가 끊긴 채 남아, Plan 은 검증 A1("Action 의 디바이스는 존재해야
     * 한다")에 걸려 저장도 못 하고 실행마다 그 Action 에서 실패한다.
     * <p>
     * 딸린 것을 디바이스 행보다 먼저 지운다 — errors.device_id 가 devices 를 참조한다.
     * <p>
     * 한 트랜잭션으로 묶는다. 시뮬레이션 삭제는 엔티티를 하나씩 지우는 파생 쿼리라 트랜잭션이
     * 있어야 하고, 중간에 실패했을 때 딸린 것만 지워지고 디바이스가 남는 상태도 막는다.
     */
    @Transactional
    public List<String> deleteDevice(Integer id) {
        // 없는 장비면 아무것도 건드리지 않는다(아래 OPC UA 표시는 트랜잭션 밖의 메모리라 되돌려지지 않는다)
        if (!deviceRepository.existsById(id)) throw new EntityNotFoundException();
        // 게이트웨이의 이 장비 노드는 남겨 Bad_ConfigurationError 를 내게 한다(§8.2). 시뮬레이션을 지우기 전에 표시한다
        AfterCommit.run(() -> opcUaRuntime.onDeviceDeleted(id));
        // 게이트웨이 자신이면 그 하위 장비 행을 지운다. 하위 장비로서의 행은 남긴다(외래키 없음)
        gatewayMemberRepository.deleteByGatewayId(id);
        stopDevice(id);
        // 인증서 폴더는 서버가 멈춘 뒤에 지운다(stopDevice 의 정지가 커밋 뒤로 미뤄지면 이것도 그 뒤에 돈다)
        AfterCommit.run(() -> opcUaRuntime.deleteCertificates(id));
        errorService.deleteErrorsByDeviceId(id);
        simulationService.deleteSimulationByDeviceId(id);
        // Action 이 하나도 안 남은 Plan 은 사라지므로 그 스케줄을 내린다. Action 만 줄어든 Plan 은
        // 그대로 둬도 된다 — 스케줄은 시각만 쥐고 있고, 실행기가 돌 때 Plan 을 다시 읽는다
        TestPlanService.PlanCleanup cleanup = testPlanService.removeDeviceFromPlans(id);
        AfterCommit.run(() -> cleanup.deleted.forEach(testPlanScheduler::unregister));
        deviceRepository.deleteById(id);
        return cleanup.deletedNames;
    }

    public void updateDevice(Device device) {
        stopDevice(device.getId());
        Device updated = deviceRepository.save(device);
        saveGatewayMembers(updated, device.getMemberIds());
        startDevice(updated);
        // 이 장비를 품은 게이트웨이의 하위 폴더(이름이 바뀌었을 수 있다)
        AfterCommit.run(() -> opcUaRuntime.onDeviceChanged(updated.getId()));
    }

    public void restartDevice(Device device) {
        stopDevice(device.getId());
        startDevice(device);
    }

    public boolean selectDeviceEnabled(Integer id) {
        return deviceRepository.findById(id).orElseThrow(EntityNotFoundException::new)
                .isDeviceEnabled();
    }

    public void updateDeviceEnabled(Integer enabled, Integer id) {
        stopDevice(id);
        Device device = deviceRepository.findById(id).orElseThrow(EntityNotFoundException::new);
        device.setEnabled(enabled);
        Device updated = deviceRepository.save(device);
        startDevice(updated);
    }

    /** 장비를 띄운다. 일괄 작업 안이면 커밋 뒤에 띄운다(AfterCommit) — 시뮬레이션·에러 목록도 그때 커밋된 것을 읽는다 */
    public void startDevice(Device device) {
        AfterCommit.run(() -> doStartDevice(device));
    }

    private void doStartDevice(Device device) {
        if (device.isDeviceEnabled()) {
            if (Protocol.NETTY_PROTOCOLS.contains(device.getProtocol())) {
                ioServerInstances.addServerInstance(device);
            } else if (device.getProtocol() == Protocol.BACNET) {
                bacnetService.addDevice(device);
            } else if (device.getProtocol() == Protocol.DB) {
                try {
                    DBClientDevice dbClientDevice = new DBClientDevice(device);
                    dbDeviceService.addDevice(dbClientDevice);
                } catch (ClassNotFoundException e) {
                    logger.error("DB Driver class '{}' not found.", device.getCommunicationSettings().get("dbdriver"));
                } catch (SQLException e) {
                    logger.error("SQL error to establish connection.", e);
                }
            }
            simulationService.startDeviceSimulations(device);
            errorService.startAllErrorSchedules(device.getId());
        }
    }

    /**
     * 장비를 멈춘다. 무엇을 멈출지(시뮬레이션·에러 목록, 프로토콜)는 지금 읽고, 멈추는 동작은 일괄 작업 안이면
     * 커밋 뒤에 한다 — 장비를 지우는 일괄 작업이면 커밋 뒤에는 그 행들을 다시 읽을 수 없다.
     */
    public void stopDevice(Integer id) {
        Device dev = this.selectDevice(id);
        simulationService.stopDeviceSimulations(id);
        errorService.stopAllErrorSchedules(id);
        Protocol protocol = dev.getProtocol();
        AfterCommit.run(() -> {
            if (Protocol.NETTY_PROTOCOLS.contains(protocol)) {
                ioServerInstances.stopServerInstance(id);
            } else if (protocol == Protocol.BACNET) {
                bacnetService.removeDevice(id);
            } else if (protocol == Protocol.DB) {
                dbDeviceService.removeDevice(id);
            }
        });
    }
}
