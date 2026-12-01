package com.onionsoftware.mk119.commtestsuite.io.opcua;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 노드 이력 링 버퍼(docs/OPC_UA_SIMULATION_DESIGN.md §6.7) */
class HistoryBufferTest {

    private static List<Double> values(HistoryBuffer.Page p) {
        return p.samples.stream().map(s -> s.value).collect(Collectors.toList());
    }

    private static HistoryBuffer filled(int capacity, int count) {
        HistoryBuffer b = new HistoryBuffer(capacity);
        for (int i = 1; i <= count; i++) b.add(i * 100L, i, 0);   // 시각 100, 200, …, 값 1, 2, …
        return b;
    }

    @Test
    void overflowDropsOldestFirst() {
        HistoryBuffer b = filled(3, 5);
        assertEquals(3, b.size());
        assertEquals(List.of(3.0, 4.0, 5.0), values(b.read(0L, null, true, 0, false, -1)));
    }

    @Test
    void forwardRangeIsStartInclusiveEndExclusive() {
        HistoryBuffer b = filled(10, 5);
        assertEquals(List.of(2.0, 3.0), values(b.read(200L, 400L, true, 0, false, -1)));
        assertEquals(List.of(3.0), values(b.read(300L, 300L, true, 0, false, -1)), "start == end 면 그 시각만");
    }

    @Test
    void reverseRangeIsLatestFirst() {
        HistoryBuffer b = filled(10, 5);
        assertEquals(List.of(4.0, 3.0), values(b.read(200L, 400L, false, 0, false, -1)), "upper 400 이하, lower 200 초과");
        assertEquals(List.of(5.0, 4.0), values(b.read(null, null, false, 2, false, -1)), "끝만 주면 가장 늦은 것부터");
    }

    @Test
    void boundsAddTheNeighbours() {
        HistoryBuffer b = filled(10, 5);
        assertEquals(List.of(1.0, 2.0, 3.0, 4.0), values(b.read(200L, 400L, true, 0, true, -1)));
    }

    @Test
    void continuationPointResumes() {
        HistoryBuffer b = filled(10, 5);
        HistoryBuffer.Page first = b.read(0L, 10_000L, true, 2, false, -1);
        assertEquals(List.of(1.0, 2.0), values(first));
        assertTrue(first.next >= 0);
        HistoryBuffer.Page second = b.read(0L, 10_000L, true, 2, false, first.next);
        assertEquals(List.of(3.0, 4.0), values(second));
        HistoryBuffer.Page third = b.read(0L, 10_000L, true, 2, false, second.next);
        assertEquals(List.of(5.0), values(third));
        assertEquals(-1, third.next);
    }

    @Test
    void continuationAfterOverflowStartsFromTheOldestLeft() {
        HistoryBuffer b = filled(3, 3);
        HistoryBuffer.Page first = b.read(0L, null, true, 1, false, -1);
        for (int i = 4; i <= 6; i++) b.add(i * 100L, i, 0);           // 1·2·3 이 밀려났다
        assertEquals(List.of(4.0), values(b.read(0L, null, true, 1, false, first.next)));
    }
}
