package com.onionsoftware.mk119.commtestsuite.simulation;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Value Simulation 실행 통계. 대시보드가 읽는다.
 *
 * <ul>
 *   <li>값 갱신 수 — 장비별 누계. {@link #sample()} 이 {@link #BUCKET_MS} 마다 차이를 재고, 초당 갱신 수는
 *       최근 {@link #WINDOW} 칸(60초) 평균으로 낸다. 5초 칸 하나로 재면 10초 주기 그룹이 칸마다 들어갔다 빠졌다 해
 *       값이 두 배와 0 사이를 오간다. 전체 평균은 {@link #HISTORY} 칸(10분)짜리 추이로 남긴다.
 *       메모리에만 두므로 재시작하면 지워진다.</li>
 *   <li>실패 중인 시뮬레이션 — 마지막 실행이 실패한 것들. 다음 실행이 성공하거나 시뮬레이션이 멈추면 빠진다.</li>
 * </ul>
 * lock 으로 건너뛴 실행은 갱신도 실패도 아니다.
 */
@Component
public class SimulationTelemetry {

    /** 초당 갱신 수를 다시 재는 간격. */
    public static final long BUCKET_MS = 5_000L;
    /** 추이 칸 수 — 5초 × 120 = 10분. */
    public static final int HISTORY = 120;
    /** 초당 갱신 수를 평균 내는 칸 수 — 5초 × 12 = 60초. */
    public static final int WINDOW = 12;

    /** 마지막 실패 하나. */
    public static final class Failure {
        private final int simulationId;
        private final String message;
        private final long at;

        Failure(int simulationId, String message, long at) {
            this.simulationId = simulationId;
            this.message = message;
            this.at = at;
        }

        public int getSimulationId() { return simulationId; }
        public String getMessage() { return message; }
        public long getAt() { return at; }
    }

    /** 장비별 갱신 누계. 여러 스케줄러 스레드가 함께 더한다. */
    private final Map<Integer, LongAdder> updates = new ConcurrentHashMap<>();
    /** 장비별 실패 중인 시뮬레이션 (simulation id → 실패). */
    private final Map<Integer, Map<Integer, Failure>> failing = new ConcurrentHashMap<>();

    // 아래는 sample() 이 쓰고 읽는 쪽이 읽는다 — this 로 잠근다.
    private final Map<Integer, Long> lastTotals = new HashMap<>();
    /** 장비별 최근 WINDOW 칸의 갱신 수. 자리는 windowNext 를 같이 쓴다. */
    private final Map<Integer, long[]> deviceDeltas = new HashMap<>();
    private final long[] totalDeltas = new long[WINDOW];
    private final double[] windowSeconds = new double[WINDOW];
    private int windowNext = 0;
    private final double[] history = new double[HISTORY];
    /** history 에 채운 칸 수(최대 HISTORY)와 다음에 쓸 자리. */
    private int historySize = 0;
    private int historyNext = 0;
    private long lastSampleAt = System.currentTimeMillis();

    /** 그룹 한 번 실행의 결과를 넣는다. */
    public void record(int deviceId, Collection<Integer> succeeded, Map<Integer, String> failed) {
        if (!succeeded.isEmpty()) {
            updates.computeIfAbsent(deviceId, k -> new LongAdder()).add(succeeded.size());
        }
        Map<Integer, Failure> current = failing.get(deviceId);
        if (current != null && !current.isEmpty()) {
            for (Integer id : succeeded) current.remove(id);
        }
        if (!failed.isEmpty()) {
            long now = System.currentTimeMillis();
            Map<Integer, Failure> map = failing.computeIfAbsent(deviceId, k -> new ConcurrentHashMap<>());
            for (Map.Entry<Integer, String> e : failed.entrySet()) {
                map.put(e.getKey(), new Failure(e.getKey(), e.getValue(), now));
            }
        }
    }

    /** 시뮬레이션이 멈추거나 지워지면 실패 표시를 지운다. */
    public void forget(int deviceId, int simulationId) {
        Map<Integer, Failure> map = failing.get(deviceId);
        if (map != null) map.remove(simulationId);
    }

    public int failingCount(int deviceId) {
        Map<Integer, Failure> map = failing.get(deviceId);
        return map == null ? 0 : map.size();
    }

    /** 가장 최근 실패. 없으면 null. */
    public Failure latestFailure(int deviceId) {
        Map<Integer, Failure> map = failing.get(deviceId);
        if (map == null) return null;
        Failure latest = null;
        for (Failure f : map.values()) {
            if (latest == null || f.at > latest.at) latest = f;
        }
        return latest;
    }

    @Scheduled(fixedRate = BUCKET_MS)
    public synchronized void sample() {
        long now = System.currentTimeMillis();
        double seconds = Math.max(0.001, (now - lastSampleAt) / 1000.0);
        lastSampleAt = now;
        long sum = 0;
        for (long[] deltas : deviceDeltas.values()) deltas[windowNext] = 0;
        for (Map.Entry<Integer, LongAdder> e : updates.entrySet()) {
            long total = e.getValue().sum();
            Long prev = lastTotals.put(e.getKey(), total);
            long delta = prev == null ? total : total - prev;
            deviceDeltas.computeIfAbsent(e.getKey(), k -> new long[WINDOW])[windowNext] = delta;
            sum += delta;
        }
        totalDeltas[windowNext] = sum;
        windowSeconds[windowNext] = seconds;
        windowNext = (windowNext + 1) % WINDOW;
        history[historyNext] = windowRate(totalDeltas);
        historyNext = (historyNext + 1) % HISTORY;
        if (historySize < HISTORY) historySize++;
    }

    /** 최근 WINDOW 칸의 평균 초당 갱신 수. */
    private double windowRate(long[] deltas) {
        double seconds = 0;
        long count = 0;
        for (int i = 0; i < WINDOW; i++) {
            seconds += windowSeconds[i];
            count += deltas[i];
        }
        return seconds <= 0 ? 0.0 : count / seconds;
    }

    /** 장비의 초당 갱신 수(최근 60초 평균). */
    public synchronized double rate(int deviceId) {
        long[] deltas = deviceDeltas.get(deviceId);
        return deltas == null ? 0.0 : windowRate(deltas);
    }

    /** 전체 초당 갱신 수(최근 60초 평균). */
    public synchronized double totalRate() {
        if (historySize == 0) return 0.0;
        return history[(historyNext - 1 + HISTORY) % HISTORY];
    }

    /** 오래된 것부터 전체 초당 갱신 수 추이. */
    public synchronized List<Double> history() {
        if (historySize == 0) return Collections.emptyList();
        List<Double> out = new ArrayList<>(historySize);
        int start = (historyNext - historySize + HISTORY) % HISTORY;
        for (int i = 0; i < historySize; i++) {
            out.add(history[(start + i) % HISTORY]);
        }
        return out;
    }
}
