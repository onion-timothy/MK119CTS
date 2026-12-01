package com.onionsoftware.mk119.commtestsuite.web;

import com.onionsoftware.mk119.commtestsuite.db.bean.Device;
import com.onionsoftware.mk119.commtestsuite.db.bean.error.SystemError;
import com.onionsoftware.mk119.commtestsuite.db.bean.TestPlan;
import com.onionsoftware.mk119.commtestsuite.db.bean.TestPlanRun;
import com.onionsoftware.mk119.commtestsuite.db.migration.StartupReport;
import com.onionsoftware.mk119.commtestsuite.db.service.DeviceService;
import com.onionsoftware.mk119.commtestsuite.db.service.SimulationService;
import com.onionsoftware.mk119.commtestsuite.db.service.TestPlanService;
import com.onionsoftware.mk119.commtestsuite.enums.ErrorMode;
import com.onionsoftware.mk119.commtestsuite.enums.Protocol;
import com.onionsoftware.mk119.commtestsuite.enums.TestPlanRunResult;
import com.onionsoftware.mk119.commtestsuite.enums.Transport;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServer;
import com.onionsoftware.mk119.commtestsuite.io.netty.IOServerInstances;
import com.onionsoftware.mk119.commtestsuite.simulation.SimulationTelemetry;
import com.onionsoftware.mk119.commtestsuite.testplan.TestPlanRunner;
import com.onionsoftware.mk119.commtestsuite.testplan.TestPlanScheduler;
import com.onionsoftware.mk119.commtestsuite.web.logs.LogBroadcaster;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 대시보드 한 화면에 필요한 것을 한 번에 돌려준다. 화면이 2초마다 읽는다.
 * 시각은 모두 epoch ms, 경과 시간은 ms 다.
 */
@RestController
@RequestMapping("/api/dashboard")
@RequiredArgsConstructor
public class DashboardController {

    /** 클라이언트가 붙어 있는데 이만큼 받은 게 없으면 No traffic. */
    static final long NO_TRAFFIC_MS = 60_000L;
    /** 기동 직후 바인드를 기다리는 시간. 이 안에서 포트가 아직 닫혀 있으면 Starting 이다. */
    static final long STARTING_GRACE_MS = 5_000L;
    private static final int RECENT_RUNS = 5;
    private static final int UP_NEXT = 3;
    private static final int WARNINGS = 20;

    /** 장비 상태. 선언 순서가 심각한 순이다 — 화면의 기본 정렬이 이 순서를 쓴다. */
    enum Status {
        BIND_FAILED("Bind failed"),
        PORT_CLOSED("Port closed"),
        FAILING("Failing"),
        ERROR_INJECTING("Error active"),
        NO_TRAFFIC("No traffic"),
        STARTING("Starting"),
        OK("OK"),
        DISABLED("Disabled");

        final String label;

        Status(String label) {
            this.label = label;
        }

        /** 문제로 세는 상태인지. */
        boolean isProblem() {
            return ordinal() <= NO_TRAFFIC.ordinal();
        }
    }

    private final DeviceService deviceService;
    private final IOServerInstances ioServerInstances;
    private final SimulationService simulationService;
    private final SimulationTelemetry simulationTelemetry;
    private final TestPlanService testPlanService;
    private final TestPlanRunner testPlanRunner;
    private final TestPlanScheduler testPlanScheduler;
    private final LogBroadcaster logBroadcaster;
    private final StartupReport startupReport;

    @GetMapping
    public Map<String, Object> dashboard() {
        long now = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("now", now);
        out.put("uptimeMs", ManagementFactory.getRuntimeMXBean().getUptime());
        out.put("database", startupReport.getDatabase());
        out.put("devices", devices(now));
        out.put("simulation", simulation());
        out.put("testPlans", testPlans());
        out.put("warnings", logBroadcaster.recentWarnings(WARNINGS));
        return out;
    }

    // ── 장비 ─────────────────────────────────────────────────────────────

    private List<Map<String, Object>> devices(long now) {
        Map<Integer, List<Integer>> intervals = simulationService.groupIntervalsByDevice();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Device d : deviceService.selectDevices()) {
            rows.add(device(d, now, intervals.getOrDefault(d.getId(), Collections.emptyList())));
        }
        return rows;
    }

    private Map<String, Object> device(Device d, long now, List<Integer> groupIntervals) {
        boolean enabled = d.isDeviceEnabled();
        boolean hasServer = Protocol.NETTY_PROTOCOLS.contains(d.getProtocol()) || d.getProtocol() == Protocol.BACNET;
        IOServer server = enabled && hasServer ? ioServerInstances.getServerInstance(d.getId()).orElse(null) : null;
        boolean tcp = d.getTransport() == Transport.TCP;

        Integer clients = null;
        long lastConnectAt = 0;
        if (server != null && tcp) {
            try {
                clients = server.getSessions().size();
                for (Long at : server.getSessions().values()) lastConnectAt = Math.max(lastConnectAt, at);
            } catch (ConcurrentModificationException ignored) {
                // 네티 스레드가 바꾸는 중이었다. 다음 읽기에서 맞는다
            }
        }
        long lastRxAt = server == null ? 0 : server.getLastRxAt();
        SystemError activeError = server == null ? null : server.getActiveSystemError();

        int failing = enabled ? simulationTelemetry.failingCount(d.getId()) : 0;
        SimulationTelemetry.Failure lastFailure = failing > 0 ? simulationTelemetry.latestFailure(d.getId()) : null;

        // 상태 — 가장 심각한 것 하나
        Status status;
        String detail = null;
        if (!enabled) {
            status = Status.DISABLED;
        } else if (server != null && server.getBindError() != null) {
            status = Status.BIND_FAILED;
            detail = d.getTransport() + " " + d.getHost() + ":" + d.getPort() + " · " + server.getBindError();
        } else if (hasServer && server == null) {
            status = Status.PORT_CLOSED;
            detail = "The server is not running";
        } else if (server != null && !server.isListening()
                && !(activeError != null && activeError.getMode() == ErrorMode.DISCONNECT)
                && now - server.getCreatedAt() >= STARTING_GRACE_MS) {
            status = Status.PORT_CLOSED;
            detail = d.getTransport() + " " + d.getHost() + ":" + d.getPort() + " is not open";
        } else if (failing > 0) {
            status = Status.FAILING;
            detail = failing + (failing == 1 ? " simulation is" : " simulations are") + " failing";
            if (lastFailure != null) detail += " · #" + lastFailure.getSimulationId() + ": " + lastFailure.getMessage();
        } else if (activeError != null) {
            status = Status.ERROR_INJECTING;
            detail = activeError.getMode() + " for " + duration(Math.max(0, server.getErrorExpireTime() - now)) + " more";
        } else if (clients != null && clients > 0 && now - Math.max(lastRxAt, lastConnectAt) >= NO_TRAFFIC_MS) {
            status = Status.NO_TRAFFIC;
            detail = clients + (clients == 1 ? " client" : " clients") + " connected · nothing received for "
                    + duration(now - Math.max(lastRxAt, lastConnectAt));
        } else if (server != null && !server.isListening() && activeError == null) {
            status = Status.STARTING;
        } else {
            status = Status.OK;
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.getId());
        m.put("name", d.getName());
        m.put("protocol", d.getProtocol());
        m.put("group", d.getGroup() == null ? null : d.getGroup().getName());
        m.put("status", status.name());
        m.put("statusLabel", status.label);
        m.put("statusRank", status.ordinal());
        m.put("problem", status.isProblem());
        m.put("detail", detail);
        m.put("hasServer", hasServer);
        m.put("listening", server != null && server.isListening());
        m.put("clients", clients);
        m.put("lastRxAgoMs", lastRxAt > 0 ? now - lastRxAt : null);
        m.put("simGroups", enabled ? groupIntervals.size() : 0);
        m.put("simIntervals", enabled ? groupIntervals : Collections.emptyList());
        m.put("simFailing", failing);
        m.put("simUpdatesPerSec", enabled ? round1(simulationTelemetry.rate(d.getId())) : 0.0);
        if (activeError != null) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("mode", activeError.getMode());
            e.put("remainingMs", Math.max(0, server.getErrorExpireTime() - now));
            m.put("error", e);
        } else {
            m.put("error", null);
        }
        return m;
    }

    // ── Value Simulation 전체 ────────────────────────────────────────────

    private Map<String, Object> simulation() {
        int groups = 0;
        for (List<Integer> list : simulationService.groupIntervalsByDevice().values()) groups += list.size();
        List<Double> history = new ArrayList<>();
        for (Double v : simulationTelemetry.history()) history.add(round1(v));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("updatesPerSec", round1(simulationTelemetry.totalRate()));
        m.put("groups", groups);
        m.put("bucketMs", SimulationTelemetry.BUCKET_MS);
        m.put("history", history);
        return m;
    }

    // ── Test Plan ────────────────────────────────────────────────────────

    private Map<String, Object> testPlans() {
        LocalDateTime now = LocalDateTime.now();
        List<TestPlan> plans = testPlanService.selectTestPlans();
        Map<Integer, String> names = new HashMap<>();
        for (TestPlan p : plans) names.put(p.getId(), p.getName());

        List<Map<String, Object>> running = new ArrayList<>();
        for (TestPlanRunner.Status s : testPlanRunner.statuses()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("planId", s.getPlanId());
            m.put("name", names.get(s.getPlanId()));
            m.put("trigger", s.getTrigger());
            m.put("startedAt", epoch(s.getStartedAt()));
            m.put("nextAction", s.getNextAction());
            m.put("totalActions", s.getTotalActions());
            m.put("nextAt", s.getNextAt());
            running.add(m);
        }

        List<Map<String, Object>> upNext = new ArrayList<>();
        for (TestPlan p : plans) {
            LocalDateTime next = testPlanScheduler.nextRun(p, now);
            if (next == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("planId", p.getId());
            m.put("name", p.getName());
            m.put("nextRunAt", epoch(next));
            upNext.add(m);
        }
        int scheduled = upNext.size();
        upNext.sort(Comparator.comparingLong(m -> (Long) m.get("nextRunAt")));
        if (upNext.size() > UP_NEXT) upNext = new ArrayList<>(upNext.subList(0, UP_NEXT));

        List<Map<String, Object>> recent = new ArrayList<>();
        for (TestPlanRun r : testPlanService.selectRecentFinishedRuns(RECENT_RUNS)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("runId", r.getId());
            m.put("planId", r.getPlan().getId());
            m.put("name", r.getPlan().getName());
            m.put("result", r.getResult());
            m.put("startedAt", epoch(r.getStartedAt()));
            m.put("endedAt", epoch(r.getEndedAt()));
            recent.add(m);
        }

        Map<TestPlanRunResult, Long> counts = testPlanService.countRunsSince(now.minusHours(24));
        long total = 0;
        for (Long c : counts.values()) total += c;

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runs24h", total);
        m.put("failed24h", counts.getOrDefault(TestPlanRunResult.FAILED, 0L));
        m.put("scheduled", scheduled);
        m.put("running", running);
        m.put("upNext", upNext);
        m.put("recent", recent);
        return m;
    }

    // ── 도우미 ───────────────────────────────────────────────────────────

    private static Long epoch(LocalDateTime t) {
        return t == null ? null : t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    /** 65000 → "1m 5s". 화면 문구용. */
    static String duration(long ms) {
        long s = ms / 1000;
        if (s < 60) return s + "s";
        long m = s / 60;
        if (m < 60) return m + "m " + (s % 60) + "s";
        long h = m / 60;
        if (h < 24) return h + "h " + (m % 60) + "m";
        return (h / 24) + "d " + (h % 24) + "h";
    }
}
