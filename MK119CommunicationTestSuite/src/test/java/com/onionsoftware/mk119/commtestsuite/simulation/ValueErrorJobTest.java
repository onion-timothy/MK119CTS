package com.onionsoftware.mk119.commtestsuite.simulation;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.bean.SimulationPolicy;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.SimulationError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.StatusError;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.ValueError;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.enums.OpcUaStatus;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServer;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ModbusData;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataChangeSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 값 에러(SIMULATION·STATUS)의 적용. STATUS 는 SIMULATION 처럼 값을 쓰고 잠그며, 같은 시간 동안 칸의 품질을 건다.
 * 설계: docs/OPC_UA_SIMULATION_DESIGN.md §7.4, docs/ERROR_SCHEMA_REDESIGN.md
 */
class ValueErrorJobTest {
    private ModbusData sd;
    private IOServerInstances instances;
    private SimulationService simulationService;
    private Simulation simulation;

    @BeforeEach
    void setUp() {
        Device device = new Device();
        device.setId(1);
        device.setName("MB");
        device.setProtocol(Protocol.MODBUS);
        SimulationPolicy p = new SimulationPolicy();
        p.setData_type(DataType.UI16AB);
        simulation = new Simulation();
        simulation.setId(7);
        simulation.setDevice(device);
        simulation.setTarget("3_0");
        simulation.setPolicies(Collections.singletonList(p));

        sd = new ModbusData(10);
        IOServer server = mock(IOServer.class);
        when(server.getServerData()).thenReturn(sd);
        instances = mock(IOServerInstances.class);
        when(instances.getServerInstance(1)).thenReturn(Optional.of(server));
        // 잠금은 진짜 ServerData 에 건다(SimulationService.stopSimulationFor 와 같은 일)
        simulationService = mock(SimulationService.class);
        doAnswer(inv -> {
            sd.stopSimulationFor(simulation.getTarget(), inv.getArgument(2), DataType.UI16AB, inv.getArgument(3));
            return null;
        }).when(simulationService).stopSimulationFor(any(), any(), anyInt(), any());
    }

    private <T extends ValueError> T error(T e, Double value, int hold) {
        e.setId(99);
        e.setFrequency(100);
        e.setInterval(5);
        e.setEnabled(1);
        e.setSimulation(simulation);
        e.setValue(value);
        e.setHoldSeconds(hold);
        return e;
    }

    private void run(ValueError e) {
        new ValueErrorJob(e, instances, null, simulationService).run();
    }

    @Test
    void statusWritesTheValueLocksAndSetsTheStatusForTheHold() throws Exception {
        sd.setServerData(simulation, 5, ServerDataChangeSource.VALUE_SIMULATION);
        StatusError e = error(new StatusError(), 0.0, 1);
        e.setStatusCode(OpcUaStatus.Bad_SensorFailure.code);
        run(e);

        assertEquals(0, sd.readValueAt("3_0").intValue(), "값을 쓴다");
        assertEquals(OpcUaStatus.Bad_SensorFailure.code, sd.statusCodeOf("3_0"), "품질을 건다");
        assertFalse(sd.setServerData(simulation, 8, ServerDataChangeSource.VALUE_SIMULATION), "잠긴 동안 시뮬레이션이 못 쓴다");

        Thread.sleep(1200);
        assertEquals(0L, sd.statusCodeOf("3_0"), "잠금과 함께 Good 으로 돌아온다");
        assertTrue(sd.setServerData(simulation, 8, ServerDataChangeSource.VALUE_SIMULATION), "풀리면 시뮬레이션이 복구한다");
        assertEquals(8, sd.readValueAt("3_0").intValue());
    }

    @Test
    void statusWithoutValueKeepsTheCurrentValue() throws Exception {
        sd.setServerData(simulation, 5, ServerDataChangeSource.VALUE_SIMULATION);
        StatusError e = error(new StatusError(), null, 10);
        e.setStatusCode(OpcUaStatus.Uncertain_LastUsableValue.code);
        run(e);

        assertEquals(5, sd.readValueAt("3_0").intValue(), "값은 그대로");
        assertEquals(OpcUaStatus.Uncertain_LastUsableValue.code, sd.statusCodeOf("3_0"));
        assertTrue(sd.isLocked("3_0", DataType.UI16AB), "지금 값을 잠근다");
    }

    @Test
    void statusIsSkippedWhenAHigherLockBlocksIt() throws Exception {
        sd.setServerData("3_0", 3, DataType.UI16AB, ServerDataChangeSource.API_WRITE, 30);
        StatusError e = error(new StatusError(), null, 10);
        e.setStatusCode(OpcUaStatus.Bad_SensorFailure.code);
        run(e);

        assertEquals(0L, sd.statusCodeOf("3_0"), "사람 잠금에 막히면 품질도 걸지 않는다");
        assertEquals(3, sd.readValueAt("3_0").intValue());
        verify(simulationService, never()).stopSimulationFor(any(), any(), anyInt(), any());
    }

    @Test
    void simulationWritesAndLocksWithoutStatus() throws Exception {
        run(error(new SimulationError(), 42.0, 10));
        assertEquals(42, sd.readValueAt("3_0").intValue());
        assertTrue(sd.isLocked("3_0", DataType.UI16AB));
        assertEquals(0L, sd.statusCodeOf("3_0"));
    }
}
