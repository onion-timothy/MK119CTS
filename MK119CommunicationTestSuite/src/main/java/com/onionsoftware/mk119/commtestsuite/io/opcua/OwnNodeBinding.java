package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.OpcUaData;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataChangeSource;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataValueRules;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Date;

/**
 * 장비 자신의 노드. Simulation 하나가 노드 하나다(docs/OPC_UA_SIMULATION_DESIGN.md §4.1). 값은 그 장비의 {@link OpcUaData} 에 있다.
 */
class OwnNodeBinding implements NodeBinding {

    private final OpcUaIOServer server;
    private final OpcUaData data;
    private final Simulation simulation;
    private final String target;
    private final DataType dataType;
    private final OpcUaTypes.Kind kind;
    private final SimulationService simulationService;

    OwnNodeBinding(OpcUaIOServer server, OpcUaData data, Simulation simulation, String target,
                   SimulationService simulationService) {
        this.server = server;
        this.data = data;
        this.simulation = simulation;
        this.target = target;
        this.dataType = simulation.getPolicies() == null || simulation.getPolicies().isEmpty()
                ? null : simulation.getPolicies().get(0).getData_type();
        this.kind = OpcUaTypes.kindOf(dataType, Protocol.OPC_UA, target);
        this.simulationService = simulationService;
    }

    @Override
    public OpcUaTypes.Kind kind() {
        return kind;
    }

    @Override
    public boolean writable() {
        return !simulation.readOnlyNode();
    }

    @Override
    public String description() {
        return simulation.getName() == null ? "" : simulation.getName();
    }

    @Override
    public DataValue read() {
        Double v = data.value(target);
        long at = data.writtenAt(target);
        DateTime source = at == 0 ? DateTime.MIN_VALUE : new DateTime(new Date(at));
        // 품질은 STATUS 에러가 건다(§7.4). 없으면 Good
        return new DataValue(OpcUaTypes.toVariant(kind, v == null ? 0 : v),
                new StatusCode(data.statusCodeOf(target)), source, DateTime.now());
    }

    @Override
    public StatusCode write(Variant value, StatusCode status) {
        Logger log = server.getPacketLogger();
        if (status != null && !status.isGood()) return new StatusCode(StatusCodes.Bad_WriteNotSupported);
        Double v = OpcUaTypes.fromVariant(value == null ? null : value.value());
        if (v == null) return new StatusCode(StatusCodes.Bad_TypeMismatch);
        String err = ServerDataValueRules.valueError(Protocol.OPC_UA, target, dataType, v);
        if (err != null) {
            if (log != null) log.info("Write {} rejected: {}", target, err);
            return new StatusCode(StatusCodes.Bad_OutOfRange);
        }
        boolean applied;
        try {
            applied = data.setServerData(simulation, v, ServerDataChangeSource.PROTOCOL_WRITE);
        } catch (Exception e) {
            LoggerFactory.getLogger("io").warn("OPC UA write failed on device {} node {}.", server.getDevice().getName(), target, e);
            return new StatusCode(StatusCodes.Bad_InternalError);
        }
        if (applied) {
            if (simulationService != null) simulationService.applyStopOnControl(simulation);
        } else if (log != null) {
            // 잠금은 장비의 성질이 아니라 시험 상태다. 응답은 Good, 값은 그대로(§6.6)
            log.info("Write {} ignored: the node is locked", target);
        }
        return StatusCode.GOOD;
    }

    @Override
    public HistoryBuffer history() {
        return data.historyOf(target);
    }

    @Override
    public boolean historizing() {
        return data.getHistorySize() > 0;
    }
}
