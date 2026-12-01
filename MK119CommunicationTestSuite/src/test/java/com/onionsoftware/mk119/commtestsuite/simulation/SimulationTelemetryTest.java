package com.onionsoftware.mk119.commtestsuite.simulation;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimulationTelemetryTest {

    private static Map<Integer, String> failed(int id, String message) {
        Map<Integer, String> m = new HashMap<>();
        m.put(id, message);
        return m;
    }

    @Test
    void failingIsClearedBySuccessOrForget() {
        SimulationTelemetry t = new SimulationTelemetry();
        t.record(1, Collections.emptyList(), failed(10, "boom"));
        t.record(1, Collections.emptyList(), failed(11, "bang"));
        assertEquals(2, t.failingCount(1));
        assertEquals(0, t.failingCount(2));

        t.record(1, Collections.singletonList(10), Collections.emptyMap());
        assertEquals(1, t.failingCount(1));
        assertEquals(11, t.latestFailure(1).getSimulationId());

        t.forget(1, 11);
        assertEquals(0, t.failingCount(1));
        assertNull(t.latestFailure(1));
    }

    @Test
    void rateIsAveragedOverTheWindow() throws InterruptedException {
        SimulationTelemetry t = new SimulationTelemetry();
        assertEquals(0.0, t.totalRate());
        assertTrue(t.history().isEmpty());

        // 첫 칸에만 갱신이 있고 다음 칸은 비어도(10초 주기 그룹) 평균은 두 칸에 걸쳐 고르게 나온다
        Thread.sleep(50);
        t.record(1, Arrays.asList(1, 2, 3, 4), Collections.emptyMap());
        t.sample();
        double first = t.rate(1);
        Thread.sleep(50);
        t.sample();
        double second = t.rate(1);
        assertTrue(first > 0);
        assertTrue(second > 0 && second < first, "empty bucket lowers the average but does not zero it");
        assertEquals(2, t.history().size());
        assertEquals(second, t.totalRate(), 1e-9);
        assertEquals(0.0, t.rate(2));
    }
}
