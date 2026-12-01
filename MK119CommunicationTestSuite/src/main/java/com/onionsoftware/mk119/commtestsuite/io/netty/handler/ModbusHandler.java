package com.onionsoftware.mk119.commtestsuite.io.netty.handler;


import org.slf4j.LoggerFactory;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.enums.DataType;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServer;
import com.onionsoftware.mk119.commtestsuite.io.netty.packet.Modbus;
import com.onionsoftware.mk119.commtestsuite.io.netty.packet.ModbusRTU;
import com.onionsoftware.mk119.commtestsuite.io.netty.packet.ModbusTCP;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ModbusData;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerData;
import com.onionsoftware.mk119.commtestsuite.io.netty.serverData.ServerDataChangeSource;
import com.onionsoftware.mk119.commtestsuite.io.netty.tool.Checksum;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

public class ModbusHandler extends MkHandler {
    final SimulationService simulationService;

    public ModbusHandler(IOServer server, SimulationService simulationService) {
        super(server);
        this.simulationService = simulationService;
    }

    @Override
    protected void generateBuffer(ChannelHandlerContext ctx, Object msg) {
        Modbus modbus = (Modbus) msg;
        // 응답 PDU(uid 부터 CRC 앞까지)는 length + 3 바이트다. TCP 헤더의 길이 칸과 RTU CRC 범위가 이것을 쓴다.
        // 읽기는 uid·FC·byte count + 데이터 length 바이트, 쓰기(FC5·6·16)는 uid·FC + 주소·값(개수) 4바이트라 length 가 3 이다
        int length = modbus.getFc() == Modbus.FC_01 || modbus.getFc() == Modbus.FC_02 ? (int) Math.ceil((double) modbus.getRequestSize() / 8) : modbus.getRequestSize() * 2;
        if (modbus.getFc() == Modbus.FC_05 || modbus.getFc() == Modbus.FC_06 || modbus.getFc() == Modbus.FC_16) length = 3;

        // 128개 읽기 요청에는 응답하지 않는다(예전 동작). 쓰기(FC5·6·16)의 requestSize 는 값·개수라 여기 걸리면 안 된다
        if (modbus.getFc() <= Modbus.FC_04 && modbus.getRequestSize() == 0x0080) {
            return;
        }
        ByteBuf out = ctx.alloc().buffer();

        // TCP Header
        if (modbus instanceof ModbusTCP) {
            ModbusTCP tcp = (ModbusTCP) modbus;
            out.writeShort(tcp.getTid());
            out.writeShort(ModbusTCP.PROTOCOL_ID);
            out.writeShort(length + 3);
        }

        // Common Header
        out.writeByte(modbus.getUid());
        out.writeByte(modbus.getFc());

        Optional<Simulation> simulationOptional;

        if (target == null) {
            out.release();
            ctx.close();
            return;
        }
        ModbusData modbusData = (ModbusData) target.getServerData();
        // Common Payload Data
        switch (modbus.getFc()) {
            case Modbus.FC_01:
            case Modbus.FC_02:
                out.writeByte(length);
                int end = modbus.getRegister() + modbus.getRequestSize();

                byte[] values = new byte[length];
                for (int i = 0; i < values.length; i++) {
                    values[i] = 0;
                    for (int j = 0; j < 8; j++) {
                        int index = i * 8 + modbus.getRegister() + j;
                        values[i] += (byte) (index < end && (modbus.getFc() == Modbus.FC_01 ? modbusData.getCoil_status().get(index) : modbusData.getInput_status().get(index)) ? 1 << j : 0);
                    }
                }
                out.writeBytes(values);
                break;
            case Modbus.FC_03:
            case Modbus.FC_04:
                out.writeByte(length);
                // 장비 레지스터 수를 넘는 칸은 0 으로 읽는다. 걸쳐 있는 읽기가 원래 그랬고(copyOfRange 가 0 으로 채운다),
                // 시작 번지부터 범위 밖이면 copyOfRange 가 예외를 던져 응답이 나가지 않았다
                short[] regs = modbus.getFc() == Modbus.FC_03 ? modbusData.getHolding_registers() : modbusData.getInput_registers();
                for (int i = 0; i < modbus.getRequestSize(); i++) {
                    int at = modbus.getRegister() + i;
                    out.writeShort(at < regs.length ? regs[at] : 0);
                }
                break;
            case Modbus.FC_05:
                out.writeShort(modbus.getRegister());
                out.writeShort(modbus.getRequestSize());
                // 응답은 쓰기 결과와 상관없이 그대로 나간다. lock 에 막혀 쓰지 못했으면 정지도 걸지 않는다.
                boolean coilApplied = false;
                try {
                    coilApplied = modbusData.setServerData("1_" + modbus.getRegister(),
                            modbus.getRequestSize() == (short) 0xff00 ? 1.0 : 0.0,
                            null, ServerDataChangeSource.PROTOCOL_WRITE);
                } catch (IllegalArgumentException e) {
                    outOfRange(e);
                } catch (Exception e) {
                    LoggerFactory.getLogger("io").error("Modbus FC_05 setServerData failed for register {}", modbus.getRegister(), e);
                }
                if (coilApplied) applyStopOnControlFor(modbusData, "1_" + modbus.getRegister());
                break;
            case Modbus.FC_06:
                out.writeShort(modbus.getRegister());
                out.writeShort(modbus.getRequestSize());
                boolean registerApplied = false;
                try {
                    registerApplied = modbusData.setServerData("3_" + modbus.getRegister(),
                            (double) modbus.getRequestSize(), DataType.SI16AB,
                            ServerDataChangeSource.PROTOCOL_WRITE);
                } catch (IllegalArgumentException e) {
                    outOfRange(e);
                } catch (Exception e) {
                    LoggerFactory.getLogger("io").error("Modbus FC_06 setServerData failed for register {}", modbus.getRegister(), e);
                }
                if (registerApplied) applyStopOnControlFor(modbusData, "3_" + modbus.getRegister());
                break;
            case Modbus.FC_16:
                out.writeShort(modbus.getRegister());
                out.writeShort(modbus.getRequestSize());
                writeMultipleRegisters(modbusData, modbus.getRegister(), modbus.getParamter());
                break;
        }

        // RTU CRC
        if (modbus instanceof ModbusRTU) {
            byte[] toCRC = new byte[length + 3];
            out.getBytes(0, toCRC, 0, length + 3);
            short crc = Checksum.getCRC16(toCRC);
            out.writeShort(crc);
        }

        sendBuffer = out;
    }

    /**
     * FC16: 레지스터 여럿을 한 번에 쓴다. 쓰기 하나이므로 덮는 칸 중 하나라도 더 높은 잠금에 막히면 전부 쓰지 않는다
     * (ServerData 의 "덮는 셀 하나라도 잠겨 있으면 쓰기 전체를 건너뛴다" 와 같다). 응답은 FC5·6 처럼 결과와 상관없이 나간다.
     * 쓴 칸에 걸린 Simulation 마다 stopOnControl 을 한 번씩 적용한다.
     */
    private void writeMultipleRegisters(ModbusData modbusData, int start, byte[] values) {
        int count = values.length / 2;
        try {
            int registerCount = modbusData.getHolding_registers().length;
            if (start + count > registerCount) {
                LoggerFactory.getLogger("io").warn("Modbus FC_16 ignored on device {}: registers {}..{} are out of range (0..{}).",
                        target.getDevice().getName(), start, start + count - 1, registerCount - 1);
                return;
            }
            for (int i = 0; i < count; i++) {
                if (modbusData.isBlockedForProtocolWrite("3_" + (start + i))) return;
            }
            Set<Simulation> written = new LinkedHashSet<>();
            for (int i = 0; i < count; i++) {
                String t = "3_" + (start + i);
                short v = (short) (((values[i * 2] & 0xff) << 8) | (values[i * 2 + 1] & 0xff));
                if (modbusData.setServerData(t, (double) v, DataType.SI16AB, ServerDataChangeSource.PROTOCOL_WRITE)) {
                    Simulation sim = modbusData.simulationFor(t);
                    if (sim != null) written.add(sim);
                }
            }
            for (Simulation sim : written) simulationService.applyStopOnControl(sim);
        } catch (Exception e) {
            LoggerFactory.getLogger("io").error("Modbus FC_16 setServerData failed for registers {}..{}", start, start + count - 1, e);
        }
    }

    /** 장비 레지스터 수를 넘는 번지에 쓰려 했다. 값은 버리고 응답은 평소대로 나간다. 스택 없이 한 줄만 남긴다 */
    private void outOfRange(IllegalArgumentException e) {
        LoggerFactory.getLogger("io").warn("Modbus write ignored on device {}: {}", target.getDevice().getName(), e.getMessage());
    }

    /**
     * 제어를 수용한 target 에 걸린 Simulation 을 찾아 stopOnControl 을 적용한다.
     * <p>
     * 예전에는 패킷마다 DB 에서 장비의 Simulation 을 모두 읽어 와 걸렀다. ServerData 의
     * 색인은 다중 레지스터가 차지하는 칸까지 들고 있어 같은 일을 조회 없이 해낸다.
     * function code 가 키에 들어 있으므로 코일(1_N) 이 레지스터 쓰기에 걸리지도 않는다.
     */
    private void applyStopOnControlFor(ServerData serverData, String target) {
        Simulation simulation = serverData.simulationFor(target);
        if (simulation != null) simulationService.applyStopOnControl(simulation);
    }
}
