package com.onionsoftware.mk119.commtestsuite.io.opcua;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 노드 하나의 이력. 크기가 정해진 링 버퍼에 (SourceTimestamp, 값, StatusCode) 를 쌓고, 넘치면 오래된 것부터 버린다.
 * HistoryRead 의 ReadRawModifiedDetails(raw)를 받는다. 설계: docs/OPC_UA_SIMULATION_DESIGN.md §6.7
 * <p>
 * 표본마다 쌓인 순번(0 부터 늘기만 한다)이 있다. ContinuationPoint 는 다음에 줄 표본의 순번이라
 * 서버가 따로 들고 있을 것이 없다. 그 사이 버퍼가 넘쳐 그 표본이 지워졌으면 남은 것 중 가장 오래된 것부터 잇는다.
 * <p>
 * 원시 배열 셋으로 두어 표본 하나가 약 24바이트다. DB 에 남기지 않는다 — 장비를 다시 띄우면 비어 있다.
 */
public final class HistoryBuffer {

    /** 표본 하나 */
    public static final class Sample {
        public final long time;
        public final double value;
        public final long status;

        Sample(long time, double value, long status) {
            this.time = time;
            this.value = value;
            this.status = status;
        }
    }

    /** 읽은 결과. {@link #next} 가 0 이상이면 아직 남은 표본이 있다(ContinuationPoint) */
    public static final class Page {
        public final List<Sample> samples;
        public final long next;

        Page(List<Sample> samples, long next) {
            this.samples = samples;
            this.next = next;
        }
    }

    private final long[] times;
    private final double[] values;
    private final long[] statuses;
    /** 지금까지 쌓은 표본 수. 다음 표본의 순번이다 */
    private long written;

    public HistoryBuffer(int capacity) {
        if (capacity <= 0) throw new IllegalArgumentException("capacity must be positive");
        times = new long[capacity];
        values = new double[capacity];
        statuses = new long[capacity];
    }

    public int capacity() {
        return times.length;
    }

    public synchronized void add(long time, double value, long status) {
        int i = (int) (written % times.length);
        times[i] = time;
        values[i] = value;
        statuses[i] = status;
        written++;
    }

    public synchronized int size() {
        return (int) Math.min(written, times.length);
    }

    /**
     * raw 읽기. OPC UA Part 11 의 ReadRawModifiedDetails 를 방향이 정해진 꼴로 받는다.
     * <ul>
     *   <li>순방향: lower 이상 upper 미만을 시간 순으로. lower == upper 면 그 시각의 표본만. upper 가 없으면 끝까지</li>
     *   <li>역방향: upper 이하 lower 초과를 늦은 것부터. upper 가 없으면 가장 늦은 것부터, lower 가 없으면 끝까지</li>
     *   <li>maxValues 0 은 끝까지</li>
     *   <li>returnBounds 면 범위 바로 밖의 표본을 하나씩 앞뒤에 붙인다(있을 때만)</li>
     * </ul>
     *
     * @param resumeFrom 이어 읽을 순번(ContinuationPoint). 처음이면 -1
     */
    public synchronized Page read(Long lower, Long upper, boolean forward, int maxValues, boolean returnBounds,
                                  long resumeFrom) {
        long oldest = Math.max(0, written - times.length);
        boolean first = resumeFrom < 0;
        List<Long> picked = new ArrayList<>();
        if (forward) {
            long from = first ? oldest : Math.max(resumeFrom, oldest);
            for (long q = from; q < written; q++) {
                long t = timeAt(q);
                if (first && lower != null && t < lower) continue;
                if (upper != null && t >= upper && !(upper.equals(lower) && t == upper)) break;
                picked.add(q);
            }
            if (returnBounds && first) {
                Long before = lower == null ? null : lastBefore(lower, oldest);
                if (before != null) picked.add(0, before);
                Long after = upper == null ? null : firstAtOrAfter(upper, oldest);
                if (after != null && !picked.contains(after)) picked.add(after);
            }
        } else {
            long from = first ? written - 1 : Math.min(resumeFrom, written - 1);
            for (long q = from; q >= oldest; q--) {
                long t = timeAt(q);
                if (first && upper != null && t > upper) continue;
                if (lower != null && t <= lower) break;
                picked.add(q);
            }
            if (returnBounds && first) {
                Long after = upper == null ? null : firstAfter(upper, oldest);
                if (after != null) picked.add(0, after);
                Long before = lower == null ? null : lastAtOrBefore(lower, oldest);
                if (before != null && !picked.contains(before)) picked.add(before);
            }
        }

        long next = -1;
        if (maxValues > 0 && picked.size() > maxValues) {
            next = picked.get(maxValues);
            picked = picked.subList(0, maxValues);
        }
        List<Sample> out = new ArrayList<>(picked.size());
        for (long q : picked) {
            int i = (int) (q % times.length);
            out.add(new Sample(times[i], values[i], statuses[i]));
        }
        return new Page(Collections.unmodifiableList(out), next);
    }

    private long timeAt(long q) {
        return times[(int) (q % times.length)];
    }

    private Long lastBefore(long t, long oldest) {
        for (long q = written - 1; q >= oldest; q--) if (timeAt(q) < t) return q;
        return null;
    }

    private Long lastAtOrBefore(long t, long oldest) {
        for (long q = written - 1; q >= oldest; q--) if (timeAt(q) <= t) return q;
        return null;
    }

    private Long firstAtOrAfter(long t, long oldest) {
        for (long q = oldest; q < written; q++) if (timeAt(q) >= t) return q;
        return null;
    }

    private Long firstAfter(long t, long oldest) {
        for (long q = oldest; q < written; q++) if (timeAt(q) > t) return q;
        return null;
    }
}
