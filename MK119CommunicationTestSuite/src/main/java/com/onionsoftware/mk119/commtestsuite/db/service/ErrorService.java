package com.onionsoftware.mk119.commtestsuite.db.service;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.Simulation;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.*;
import com.onionsoftware.mk119.commtestsuite.db.repository.DeviceRepository;
import com.onionsoftware.mk119.commtestsuite.db.repository.ErrorRepository;
import com.onionsoftware.mk119.commtestsuite.db.repository.SimulationRepository;
import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServer;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import com.onionsoftware.mk119.commtestsuite.simulation.ErrorJobFactory;
import com.onionsoftware.mk119.commtestsuite.simulation.JitteredTrigger;
import com.onionsoftware.mk119.commtestsuite.web.bean.ErrorForm;
import lombok.RequiredArgsConstructor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.PeriodicTrigger;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.persistence.EntityNotFoundException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 에러의 저장과 스케줄. 쓰기는 모두 {@link ErrorValidator} 를 지난다(만들기·고치기·일괄 등록·복사).
 * 설계: docs/ERROR_SCHEMA_REDESIGN.md
 */
@Service
@RequiredArgsConstructor
public class ErrorService {
    final ErrorRepository errorRepository;
    final DeviceRepository deviceRepository;
    final SimulationRepository simulationRepository;
    final ThreadPoolTaskScheduler threadPoolTaskScheduler;
    final ErrorJobFactory errorJobFactory;

    /** Key: errorId, Value: ScheduledFuture */
    private final Map<Integer, ScheduledFuture<?>> errorSchedules = new ConcurrentHashMap<>();

    @Autowired
    @Lazy
    private IOServerInstances ioServerInstances;

    /** 검사에 걸린 쓰기. 메시지는 화면에 그대로 보인다 */
    public static class InvalidErrorException extends RuntimeException {
        public InvalidErrorException(String message) {
            super(message);
        }
    }

    // ── 조회 ──

    public List<DeviceError> selectErrorsByDeviceId(Integer deviceId) {
        return errorRepository.findByDeviceIdOrderByIdAsc(deviceId);
    }

    public List<DeviceError> selectEnabledErrorsByDeviceId(Integer deviceId) {
        return errorRepository.findByDeviceIdAndEnabledOrderByIdAsc(deviceId, DeviceError.ERROR_ENABLED);
    }

    public DeviceError selectErrorById(Integer errorId) {
        return errorRepository.findById(errorId).orElseThrow(EntityNotFoundException::new);
    }

    // ── 쓰기 ──

    /** 검사 문맥: 장비 프로토콜과 시뮬레이션 목록 */
    public ErrorValidator.Context contextOf(Device device, ErrorMode existingMode) {
        Map<Integer, String> sims = new LinkedHashMap<>();
        for (Simulation s : simulationRepository.findSimulationsByDeviceId(device.getId())) sims.put(s.getId(), s.getName());
        return new ErrorValidator.Context(device.getProtocol(), sims, existingMode);
    }

    /** 검사만. 문제가 없으면 null */
    public String validate(Device device, ErrorForm form) {
        return ErrorValidator.validate(form, contextOf(device, null));
    }

    @Transactional
    public DeviceError create(Integer deviceId, ErrorForm form) {
        Device device = deviceRepository.findById(deviceId).orElseThrow(EntityNotFoundException::new);
        String problem = ErrorValidator.validate(form, contextOf(device, null));
        if (problem != null) throw new InvalidErrorException(problem);
        DeviceError e = DeviceError.newOf(ErrorValidator.modeOf(form.getMode()));
        e.setDevice(device);
        apply(e, form, device);
        DeviceError saved = errorRepository.save(e);
        afterChange(saved);
        return saved;
    }

    @Transactional
    public DeviceError update(Integer errorId, ErrorForm form) {
        DeviceError e = selectErrorById(errorId);
        String problem = ErrorValidator.validate(form, contextOf(e.getDevice(), e.getMode()));
        if (problem != null) throw new InvalidErrorException(problem);
        stopErrorSchedule(errorId);
        apply(e, form, e.getDevice());
        DeviceError saved = errorRepository.save(e);
        afterChange(saved);
        return saved;
    }

    @Transactional
    public void setEnabled(Integer errorId, int enabled) {
        if (enabled != DeviceError.ERROR_ENABLED && enabled != DeviceError.ERROR_DISABLED) {
            throw new InvalidErrorException("Enabled must be 0 or 1.");
        }
        DeviceError e = selectErrorById(errorId);
        e.setEnabled(enabled);
        DeviceError saved = errorRepository.save(e);
        if (enabled == DeviceError.ERROR_ENABLED) {
            afterChange(saved);
        } else {
            stopErrorSchedule(errorId);
            resetErrorStateStats(saved.getDevice().getId());
        }
    }

    @Transactional
    public void deleteError(Integer errorId) {
        Optional<DeviceError> found = errorRepository.findById(errorId);
        if (!found.isPresent()) return;
        stopErrorSchedule(errorId);
        errorRepository.delete(found.get());
        resetErrorStateStats(found.get().getDevice().getId());
    }

    /**
     * 장비의 에러를 모두 지운다. 장비를 지울 때 함께 불린다 —
     * errors.device_id 가 devices 를 참조하므로 남겨 두면 장비 삭제가 막힌다.
     */
    @Transactional
    public void deleteErrorsByDeviceId(Integer deviceId) {
        stopAllErrorSchedules(deviceId);
        errorRepository.deleteAll(errorRepository.findByDeviceIdOrderByIdAsc(deviceId));
    }

    /** 이 시뮬레이션을 대상으로 한 값 에러(SIMULATION·STATUS). 시뮬레이션 삭제 확인 창이 센다 */
    public List<DeviceError> selectErrorsBySimulationId(Integer simulationId) {
        List<DeviceError> out = new ArrayList<>(errorRepository.findSimulationErrorsBySimulationId(simulationId));
        out.addAll(errorRepository.findStatusErrorsBySimulationId(simulationId));
        return out;
    }

    /** 시뮬레이션을 지우기 전에 그것을 대상으로 한 값 에러를 멈추고 지운다. 지운 수 */
    @Transactional
    public int deleteErrorsBySimulationId(Integer simulationId) {
        List<DeviceError> errors = selectErrorsBySimulationId(simulationId);
        for (DeviceError e : errors) stopErrorSchedule(e.getId());
        errorRepository.deleteAll(errors);
        if (!errors.isEmpty()) resetErrorStateStats(errors.get(0).getDevice().getId());
        return errors.size();
    }

    /**
     * 에러를 다른 장비로 deploy 한다. 값 에러는 대상 장비에서 같은 이름의 시뮬레이션을 찾는다.
     * 복사본을 대상 장비 기준으로 모두 먼저 검사하고, 하나라도 걸리면 아무것도 넣지 않는다(BatchRefusedException).
     * 같은 트랜잭션에서 방금 넣은 시뮬레이션도 찾는다(장비 Deploy to new 가 시뮬레이션 다음에 부른다). docs/BULK_ATOMICITY_PLAN.md §3
     */
    @Transactional
    public Map<String, Object> deploy(List<Integer> errorIds, List<Integer> targetDeviceIds) {
        List<String> problems = new ArrayList<>();
        List<DeviceError> sources = new ArrayList<>();
        for (Integer id : errorIds) {
            Optional<DeviceError> e = errorRepository.findById(id);
            if (e.isPresent()) sources.add(e.get());
            else problems.add("Error " + id + " does not exist.");
        }
        List<Device> targets = new ArrayList<>();
        for (Integer targetId : targetDeviceIds) {
            Optional<Device> target = deviceRepository.findById(targetId);
            if (target.isPresent()) targets.add(target.get());
            else problems.add("Device " + targetId + " does not exist.");
        }
        for (Device target : targets) {
            ErrorValidator.Context ctx = contextOf(target, null);
            for (DeviceError src : sources) {
                String problem = ErrorValidator.validate(formOf(src), ctx);
                if (problem != null) problems.add(target.getName() + " ← " + src.getMode() + " error " + src.getId() + ": " + problem);
            }
        }
        BatchRefusedException.throwIfAny(problems);

        List<Map<String, Object>> created = new ArrayList<>();
        for (Device target : targets) {
            for (DeviceError src : sources) {
                DeviceError e = DeviceError.newOf(src.getMode());
                e.setDevice(target);
                apply(e, formOf(src), target);
                DeviceError saved = errorRepository.save(e);
                afterChange(saved);
                Map<String, Object> info = new LinkedHashMap<>();
                info.put("id", saved.getId());
                info.put("deviceId", target.getId());
                info.put("mode", saved.getMode().name());
                created.add(info);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        return out;
    }

    /** 일괄 등록 검사. 행마다 "error" 칸(문제가 없으면 null)을 붙여 돌려준다 */
    public List<Map<String, Object>> validateBatch(Integer deviceId, List<Map<String, Object>> rows) {
        Device device = deviceRepository.findById(deviceId).orElseThrow(EntityNotFoundException::new);
        ErrorValidator.Context ctx = contextOf(device, null);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> row = new LinkedHashMap<>(r);
            row.put("error", batchProblem(r, ctx));
            out.add(row);
        }
        return out;
    }

    /** 일괄 등록. 다시 검사하고, 하나라도 걸리면 아무것도 넣지 않는다(BatchRefusedException) */
    @Transactional
    public Map<String, Object> insertBatch(Integer deviceId, List<Map<String, Object>> rows) {
        Device device = deviceRepository.findById(deviceId).orElseThrow(EntityNotFoundException::new);
        ErrorValidator.Context ctx = contextOf(device, null);
        // 모두 먼저 검사한다. 하나라도 걸리면 아무것도 넣지 않는다(docs/BULK_ATOMICITY_PLAN.md §3)
        List<String> problems = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            String problem = batchProblem(rows.get(i), ctx);
            if (problem != null) {
                problems.add("error #" + (i + 1) + " (" + ErrorForm.fromRow(rows.get(i)).getMode() + "): " + problem);
            }
        }
        BatchRefusedException.throwIfAny(problems);
        List<Map<String, Object>> created = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            ErrorForm form = ErrorForm.fromRow(row);
            DeviceError e = DeviceError.newOf(ErrorValidator.modeOf(form.getMode()));
            e.setDevice(device);
            apply(e, form, device);
            DeviceError saved = errorRepository.save(e);
            afterChange(saved);
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("id", saved.getId());
            info.put("mode", saved.getMode().name());
            created.add(info);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        return out;
    }

    /** 일괄 등록 한 행의 문제. 모르는 열을 먼저 본다(화면 batchAddErrors.html 의 validateRow 와 같다) */
    private static String batchProblem(Map<String, Object> row, ErrorValidator.Context ctx) {
        String unknown = ErrorForm.unknownColumn(row);
        if (unknown != null) return "Unknown column \"" + unknown + "\".";
        return ErrorValidator.validate(ErrorForm.fromRow(row), ctx);
    }

    /** 검사를 지난 값을 엔터티에 옮긴다. 모드 칸은 검사가 있음을 보장한다 */
    private void apply(DeviceError e, ErrorForm f, Device device) {
        e.setFrequency(f.getFrequency().intValue());
        e.setInterval(f.getInterval().intValue());
        e.setEnabled(f.getEnabled() == null ? DeviceError.ERROR_ENABLED : f.getEnabled().intValue());
        if (e instanceof SystemError) ((SystemError) e).setDurationSeconds(f.getDurationSeconds().intValue());
        if (e instanceof TimeoutError) ((TimeoutError) e).setDelaySeconds(f.getDelaySeconds().intValue());
        if (e instanceof GarbageError) ((GarbageError) e).setLength(f.getLength().intValue());
        if (e instanceof ValueError) {
            ValueError ve = (ValueError) e;
            ve.setSimulation(simulationOf(device, f));
            ve.setValue(f.getValue());
            ve.setHoldSeconds(f.getHoldSeconds() == null ? 0 : f.getHoldSeconds().intValue());
        }
        if (e instanceof StatusError) ((StatusError) e).setStatusCode(f.getStatusCode().longValue());
    }

    private Simulation simulationOf(Device device, ErrorForm f) {
        if (f.getSimulationId() != null) {
            return simulationRepository.findById(f.getSimulationId().intValue()).orElseThrow(EntityNotFoundException::new);
        }
        String name = f.getSimulationName().trim();
        for (Simulation s : simulationRepository.findSimulationsByDeviceId(device.getId())) {
            if (name.equals(s.getName())) return s;
        }
        throw new EntityNotFoundException("Simulation " + name);
    }

    /** 엔터티를 폼으로. 복사가 쓴다 — 값 에러는 시뮬레이션을 이름으로 옮긴다 */
    static ErrorForm formOf(DeviceError e) {
        ErrorForm f = new ErrorForm();
        f.setMode(e.getMode().name());
        f.setFrequency((double) e.getFrequency());
        f.setInterval((double) e.getInterval());
        f.setEnabled((double) e.getEnabled());
        if (e instanceof SystemError) f.setDurationSeconds((double) ((SystemError) e).getDurationSeconds());
        if (e instanceof TimeoutError) f.setDelaySeconds((double) ((TimeoutError) e).getDelaySeconds());
        if (e instanceof GarbageError) f.setLength((double) ((GarbageError) e).getLength());
        if (e instanceof ValueError) {
            ValueError ve = (ValueError) e;
            f.setSimulationName(ve.getSimulation() == null ? null : ve.getSimulation().getName());
            f.setValue(ve.getValue());
            f.setHoldSeconds((double) ve.getHoldSeconds());
        }
        if (e instanceof StatusError) f.setStatusCode((double) ((StatusError) e).getStatusCode());
        return f;
    }

    /** 저장 뒤: 스케줄을 다시 걸고 그 장비의 점유 통계를 지금부터 다시 센다 */
    private void afterChange(DeviceError saved) {
        resetErrorStateStats(saved.getDevice().getId());
        startErrorSchedule(saved);
    }

    /**
     * 에러 구성이 바뀌었을 때(추가·수정·삭제·켜고 끄기) 그 장비의 점유 통계를 지금부터 다시 센다.
     * 바뀌기 전의 시간이 섞이면 Actual 비율이 새 구성을 보여 주지 못한다 — 오래 떠 있던 서버면 NORMAL 이 부푼다.
     */
    private void resetErrorStateStats(Integer deviceId) {
        AfterCommit.run(() -> ioServerInstances.getServerInstance(deviceId).ifPresent(IOServer::resetErrorStateStats));
    }

    // ── 에러 시뮬레이션 스케줄링 ──

    /**
     * Error를 스케줄에 등록한다.
     * 종류에 따라 다른 Runnable이 스케줄되며 (값 에러 vs 시스템 에러) 동일한 interval 파이프라인을 사용한다.
     */
    public void startErrorSchedule(DeviceError error) {
        // 디바이스 재기동이 아닌 단건 add/update 경로 — 전체 지터 창에서 랜덤.
        // 이 경로로 들어온 에러는 우선순위가 랜덤이다 (문서 참조).
        startErrorScheduleAt(error, JitteredTrigger.jitterMs((long) error.getInterval() * 1000L));
    }

    /**
     * 지정된 초기 지연(ms)으로 스케줄을 등록한다. {@link #startAllErrorSchedules} 가 로드 순서별
     * 지터 슬롯을 계산해 넘긴다. 외부 호출은 {@link #startErrorSchedule(DeviceError)} 를 사용.
     */
    private void startErrorScheduleAt(DeviceError error, long initialDelayMs) {
        // 일괄 작업 안이면 커밋 뒤에 건다(AfterCommit)
        AfterCommit.run(() -> doStartErrorScheduleAt(error, initialDelayMs));
    }

    private void doStartErrorScheduleAt(DeviceError error, long initialDelayMs) {
        if (!error.isErrorEnabled())
            return;
        if (error.getInterval() <= 0)
            return;

        stopErrorSchedule(error.getId());

        int deviceId = error.getDevice().getId();
        Runnable task = errorJobFactory.create(error);

        // 에러 판정도 ServerData 를 건드리므로 시뮬레이션과 같은 이유로 첫 실행을 흩는다.
        PeriodicTrigger trigger = JitteredTrigger.ofSecondsWithInitialDelay(error.getInterval(), initialDelayMs);
        ScheduledFuture<?> future = threadPoolTaskScheduler.schedule(task, trigger);
        errorSchedules.put(error.getId(), future);

        LoggerFactory.getLogger("simulation").info("Error schedule started: error {} on device {}, mode={}, interval={}s, frequency={}%, initialDelay={}ms", error.getId(), deviceId, error.getMode(), error.getInterval(), error.getFrequency(), initialDelayMs);
    }

    /**
     * 에러 스케줄을 중지한다. 그 에러가 장비 서버에 걸려 있으면 함께 푼다.
     */
    public void stopErrorSchedule(Integer errorId) {
        AfterCommit.run(() -> doStopErrorSchedule(errorId));
    }

    private void doStopErrorSchedule(Integer errorId) {
        ScheduledFuture<?> future = errorSchedules.remove(errorId);
        if (future != null) {
            future.cancel(true);
            LoggerFactory.getLogger("simulation").info("Error schedule stopped: error {}", errorId);
        }
        if (ioServerInstances == null) return;
        for (IOServer server : ioServerInstances.getServers().values()) {
            SystemError active = server.getActiveSystemError();
            if (active != null && errorId.equals(active.getId())) server.deactivateSystemError();
        }
    }

    /**
     * 디바이스의 모든 활성 에러 스케줄을 시작한다 (값 에러 포함).
     * 디바이스 시작 시 호출된다.
     *
     * <p><b>우선순위 규칙:</b> 시스템 에러는 디바이스 당 한 번에 하나만 활성이고, 매 사이클에
     * 먼저 틱한 에러가 shouldFire 를 굴릴 기회를 갖는다. 따라서 "먼저 등록된(ID 가 작은) 에러"
     * 가 매 사이클 선권을 갖도록 지터 슬롯을 분배한다 — 전체 2s 지터 창을 N 등분해서,
     * ID 순으로 [0, w/N), [w/N, 2w/N), ... 슬롯을 할당하고 각 슬롯 안에서는 랜덤.
     * interval 보장은 유지되고 (매 사이클 60s 는 그대로), 같은 사이클 내 틱 순서만 로드 순서로 고정됨.
     *
     * <p>단건 add/update 로 들어오는 에러는 {@link #startErrorSchedule(DeviceError)} 를 거쳐
     * 전체 창 랜덤으로 등록된다. 우선순위를 다시 정렬하려면 디바이스를 재기동해야 한다.
     */
    public void startAllErrorSchedules(Integer deviceId) {
        List<DeviceError> errors = new ArrayList<>(selectEnabledErrorsByDeviceId(deviceId));
        errors.sort(Comparator.comparingInt(DeviceError::getId));
        int n = errors.size();
        long window = JitteredTrigger.MAX_JITTER_MS;
        long slot = n > 0 ? Math.max(1L, window / n) : window;
        for (int i = 0; i < n; i++) {
            long slotStart = (long) i * slot;
            long slotWidth = (i == n - 1) ? Math.max(1L, window - slotStart) : slot;
            long initialDelay = slotStart + ThreadLocalRandom.current().nextLong(slotWidth);
            startErrorScheduleAt(errors.get(i), initialDelay);
        }
    }

    /**
     * 디바이스의 모든 에러 스케줄을 중지한다.
     * 디바이스 중지 시 호출된다.
     */
    public void stopAllErrorSchedules(Integer deviceId) {
        for (DeviceError error : selectErrorsByDeviceId(deviceId)) {
            stopErrorSchedule(error.getId());
        }
    }
}
