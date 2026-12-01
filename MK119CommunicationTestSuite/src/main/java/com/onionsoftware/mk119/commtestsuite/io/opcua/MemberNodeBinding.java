package com.onionsoftware.mk119.commtestsuite.io.opcua;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServer;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ProtocolWritability;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerData;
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
 * 게이트웨이의 하위 장비 노드(docs/OPC_UA_SIMULATION_DESIGN.md §4.5·§6.5). 값을 따로 두지 않고 늘 하위 장비의 ServerData 를 본다.
 * <pre>
 * Read:  지워짐 → Bad_ConfigurationError, 꺼짐·기동 실패 → Bad_NoCommunication,
 *        System Error 중 → 마지막 값 + Bad_CommunicationError, 그 밖 → readTyped + Good
 * Write: 지워짐·꺼짐은 위와 같다. 범위 밖 → Bad_OutOfRange. 하위 장비의 잠금에 막히면 Good + 로그
 * </pre>
 * 하위 장비 서버는 읽을 때마다 찾는다 — 하위 장비가 다시 떠도 옛 객체를 붙들지 않는다.
 */
class MemberNodeBinding implements NodeBinding {

    private final OpcUaIOServer gateway;
    private final OpcUaRuntime runtime;
    private final OpcUaIOServer.MemberState member;
    private final Device device;
    private final Simulation simulation;
    /** 하위 장비 프로토콜로 정규화한 target */
    private final String target;
    private final DataType dataType;
    private final OpcUaTypes.Kind kind;
    private final boolean writable;
    private final SimulationService simulationService;

    MemberNodeBinding(OpcUaIOServer gateway, OpcUaRuntime runtime, OpcUaIOServer.MemberState member, Device device,
                      Simulation simulation, String target, SimulationService simulationService) {
        this.gateway = gateway;
        this.runtime = runtime;
        this.member = member;
        this.device = device;
        this.simulation = simulation;
        this.target = target;
        this.dataType = simulation.getPolicies() == null || simulation.getPolicies().isEmpty()
                ? null : simulation.getPolicies().get(0).getData_type();
        this.kind = OpcUaTypes.kindOf(dataType, device.getProtocol(), target);
        this.writable = ProtocolWritability.isClientWritable(device, target);
        this.simulationService = simulationService;
    }

    @Override
    public OpcUaTypes.Kind kind() {
        return kind;
    }

    @Override
    public boolean writable() {
        return writable;
    }

    @Override
    public String description() {
        return device.getName() + " / " + (simulation.getName() == null ? "" : simulation.getName());
    }

    /** 하위 장비 서버. 꺼졌거나 포트를 열지 못했으면 null */
    private IOServer server() {
        IOServer s = runtime.serverOf(member.id);
        if (s == null || s.getServerData() == null || s.getBindError() != null) return null;
        return s;
    }

    @Override
    public DataValue read() {
        if (runtime.isDeleted(member.id)) return new DataValue(new StatusCode(StatusCodes.Bad_ConfigurationError));
        IOServer s = server();
        if (s == null) return new DataValue(new StatusCode(StatusCodes.Bad_NoCommunication));
        Double v = s.getServerData().readTyped(target, dataType);
        long at = member.writtenAt(target);
        DateTime source = at == 0 ? DateTime.MIN_VALUE : new DateTime(new Date(at));
        // 하위 장비의 System Error 는 노드 품질로만 보인다(§6.5). 값은 마지막 값
        long status = s.getActiveSystemError() != null ? StatusCodes.Bad_CommunicationError : 0;
        return new DataValue(OpcUaTypes.toVariant(kind, v == null ? 0 : v), new StatusCode(status), source, DateTime.now());
    }

    @Override
    public StatusCode write(Variant value, StatusCode status) {
        Logger log = gateway.getPacketLogger();
        if (runtime.isDeleted(member.id)) return new StatusCode(StatusCodes.Bad_ConfigurationError);
        IOServer s = server();
        if (s == null) return new StatusCode(StatusCodes.Bad_NoCommunication);
        if (status != null && !status.isGood()) return new StatusCode(StatusCodes.Bad_WriteNotSupported);
        Double v = OpcUaTypes.fromVariant(value == null ? null : value.value());
        if (v == null) return new StatusCode(StatusCodes.Bad_TypeMismatch);
        String err = ServerDataValueRules.valueError(device.getProtocol(), target, dataType, v);
        if (err != null) {
            if (log != null) log.info("Write {}.{} rejected: {}", device.getName(), target, err);
            return new StatusCode(StatusCodes.Bad_OutOfRange);
        }
        ServerData sd = s.getServerData();
        boolean applied;
        try {
            // 하위 장비의 잠금 규칙을 그대로 탄다
            applied = sd.setServerData(simulation, v, ServerDataChangeSource.PROTOCOL_WRITE);
        } catch (Exception e) {
            LoggerFactory.getLogger("io").warn("OPC UA gateway {} failed to write {}.{}.", gateway.getDevice().getName(),
                    device.getName(), target, e);
            return new StatusCode(StatusCodes.Bad_InternalError);
        }
        if (applied) {
            if (simulationService != null) simulationService.applyStopOnControl(simulation);
        } else if (log != null) {
            log.info("Write {}.{} ignored: the target is locked on the member device", device.getName(), target);
        }
        return StatusCode.GOOD;
    }

    @Override
    public HistoryBuffer history() {
        return member.history(target);
    }

    @Override
    public boolean historizing() {
        return member.historySize > 0;
    }
}
