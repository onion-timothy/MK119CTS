package com.onionsoftware.mk119.commtestsuite.simulation;

import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.bean.SimulationPolicy;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.StatusError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.ValueError;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.enums.OpcUaStatus;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.io.db.DBDeviceService;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerData;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataChangeSource;
import lombok.RequiredArgsConstructor;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * 값 에러(SIMULATION·STATUS)의 확률 판정과 적용. 시스템 에러와 달리 장비 서버 플래그가 아니라 값을 바꾼다.
 * <ol>
 *   <li>value 를 ServerData 에 ERROR_SIMULATION 으로 쓴다(DB 장비는 SQL). STATUS 이고 value 가 비면 쓰지 않고 지금 값을 둔다</li>
 *   <li>holdSeconds 동안 잠근다 — 그동안 시뮬레이션이 값을 바꾸지 못하고, 풀리면 다음 주기에 되돌린다</li>
 *   <li>STATUS 면 같은 시간 동안 칸의 품질(StatusCode)을 건다</li>
 * </ol>
 * 더 높은 잠금에 막혀 1을 하지 못하면 발생하지 않은 것으로 보고 2·3 도 하지 않는다.
 */
@RequiredArgsConstructor
public class ValueErrorJob implements Runnable {
    private final ValueError error;
    private final IOServerInstances ioServerInstances;
    private final DBDeviceService dbDeviceService;
    private final SimulationService simulationService;

    @Override
    public void run() {
        if (!error.isErrorEnabled() || error.getSimulation() == null) return;
        if (!error.shouldFire()) return;

        Simulation simulation = error.getSimulation();
        Protocol protocol = simulation.getDevice().getProtocol();
        Double value = error.getValue();

        boolean applied;
        if (protocol == Protocol.DB) {
            // DB 장비는 ServerData 가 없어 잠금·품질을 걸 곳이 없다. 값만 SQL 로 쓴다(검사가 STATUS 를 막는다)
            applied = value != null && applyToDb(simulation, value);
        } else if (protocol == Protocol.BACNET || Protocol.NETTY_PROTOCOLS.contains(protocol)) {
            applied = applyToServerData(simulation, value);
        } else {
            LoggerFactory.getLogger("simulation").warn("ValueErrorJob: unsupported protocol {} for error {}", protocol, error.getId());
            return;
        }

        // 쓰지 못했으면 발생하지 않은 것이다. 로그도 정지도 남기지 않는다.
        if (!applied) return;

        if (value != null) {
            LoggerFactory.getLogger("simulation").info("{} error occurred on device {}({}) target {} with value {}", error.getMode(), simulation.getDevice().getName(), simulation.getDevice().getId(), simulation.getTarget(), value);
        } else {
            LoggerFactory.getLogger("simulation").info("{} error occurred on device {}({}) target {}, keeping the current value", error.getMode(), simulation.getDevice().getName(), simulation.getDevice().getId(), simulation.getTarget());
        }

        int hold = error.getHoldSeconds();
        // 품질을 잠금보다 먼저 건다. 잠금 알림이 Server Data 화면에 품질을 함께 싣고 간다(잠금과 품질은 같은 시간 동안)
        if (error instanceof StatusError && protocol != Protocol.DB) applyStatus((StatusError) error, simulation, hold);

        // holdSeconds 는 쓰기 보호로 건다. API write 의 lock 과 같은 수단이라
        // 정지 중에는 ACCUMULATE 누적과 SEQUENCE 위치도 나아가지 않는다. 0 이면 잠그지 않는다.
        if (hold > 0 && protocol != Protocol.DB) {
            simulationService.stopSimulationFor(simulation.getDevice(), simulation, hold,
                    ServerDataChangeSource.ERROR_SIMULATION);
            LoggerFactory.getLogger("simulation").info("Simulation stopped for device {}({}) target {} for {}s.", simulation.getDevice().getName(), simulation.getDevice().getId(), simulation.getTarget(), hold);
        }

    }

    private void applyStatus(StatusError status, Simulation simulation, int hold) {
        long code = status.getStatusCode();
        ioServerInstances.getServerInstance(simulation.getDevice().getId()).ifPresent(server -> {
            ServerData serverData = server.getServerData();
            if (serverData != null) serverData.applyStatus(simulation.getTarget(), code, hold);
        });
        OpcUaStatus named = OpcUaStatus.ofCode(code);
        LoggerFactory.getLogger("simulation").info("Status {} set on device {}({}) target {} for {}s.", named == null ? String.format("0x%08X", code) : named.name(), simulation.getDevice().getName(), simulation.getDevice().getId(), simulation.getTarget(), hold);
    }

    /**
     * ServerData 에 에러 값을 쓴다. value 가 null 이면 쓰지 않고 "쓸 수 있었는가" 만 본다.
     * <p>
     * 사용자가 Server Data 화면에서 건 잠금이 최우선이다. 거기에 막히면 쓰기는 실패하고,
     * 그 사실을 남긴다. 예전에는 막혀도 성공으로 보고 "에러 발생" 로그와 정지를 함께 남겨
     * 쓰지도 못한 에러가 시뮬레이션을 멈춰 세웠다.
     */
    private boolean applyToServerData(Simulation simulation, Double value) {
        return ioServerInstances.getServerInstance(simulation.getDevice().getId())
                .map(server -> {
                    ServerData serverData = server.getServerData();
                    if (serverData == null) return false;
                    try {
                        boolean ok = value != null
                                ? serverData.setServerData(simulation, value, ServerDataChangeSource.ERROR_SIMULATION)
                                : !serverData.isBlocked(simulation, ServerDataChangeSource.ERROR_SIMULATION);
                        if (ok) return true;
                        LoggerFactory.getLogger("simulation").warn("{} error rejected on device {}({}) target {}: "
                                        + "the target is locked. The error was not applied.", error.getMode(), simulation.getDevice().getName(), simulation.getDevice().getId(), simulation.getTarget());
                        return false;
                    } catch (Exception e) {
                        LoggerFactory.getLogger("simulation").error("ValueErrorJob setServerData failed on device {}({}) target {}", simulation.getDevice().getName(), simulation.getDevice().getId(), simulation.getTarget(), e);
                        return false;
                    }
                }).orElse(false);
    }

    private boolean applyToDb(Simulation simulation, double value) {
        Connection connection = dbDeviceService.getConnection(simulation.getDevice());
        if (connection == null) {
            LoggerFactory.getLogger("simulation").warn("ValueErrorJob: no DB connection for device {}", simulation.getDevice().getName());
            return false;
        }
        String replaced = simulation.getTarget();
        for (SimulationPolicy policy : simulation.getPolicies()) {
            replaced = replaced.replaceAll("\\$\\{" + policy.getId() + "}", Double.toString(value));
        }
        try {
            PreparedStatement pstmt = connection.prepareStatement(replaced);
            int res = pstmt.executeUpdate();
            if (res == 0) {
                LoggerFactory.getLogger("simulation").warn("ValueErrorJob DB device {} target {} has no effect.", simulation.getDevice().getName(), simulation.getTarget());
            }
            return true;
        } catch (SQLException e) {
            LoggerFactory.getLogger("simulation").error("ValueErrorJob DB device {} SQL error : {}", simulation.getDevice().getName(), simulation.getTarget(), e);
            return false;
        }
    }
}
