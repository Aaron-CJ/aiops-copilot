package com.aiops.aiopscopilot.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 实时看板遥测聚合的单元测试：只验证内存聚合与边界，不依赖 Spring / Prometheus。
 */
class OpsDashboardServiceTest {

    private IncidentStore incidentStore;
    private OpsDashboardService service;

    @BeforeEach
    void setUp() {
        incidentStore = new IncidentStore();
        service = new OpsDashboardService(incidentStore);
    }

    @Test
    void overviewBeforeFirstInspectionIsPending() {
        Map<String, Object> overview = service.overview();

        Map<String, Object> inspection = map(overview.get("inspection"));
        assertEquals("PENDING", inspection.get("status"));
        assertFalse((Boolean) inspection.get("inspecting"));
        assertEquals(60, inspection.get("intervalSeconds"));
        assertTrue(list(overview.get("targets")).isEmpty());
        assertTrue(list(overview.get("history")).isEmpty());
        assertTrue(list(overview.get("incidents")).isEmpty());
    }

    @Test
    void recordRoundExposesMetricsHistoryAndIncidents() {
        incidentStore.recordOrUpdate("CRITICAL|APP=cmdb;BLOCKED=2;", "critical",
                "阻塞线程异常", "疑似线程池打满", "检查线程池队列");

        sampleSnapshot();
        service.recordRound(sampleSnapshot(), "warning", 1432, false, Map.of("cmdb", "warning"));

        Map<String, Object> overview = service.overview();
        Map<String, Object> inspection = map(overview.get("inspection"));
        assertEquals("warning", inspection.get("status"));
        assertEquals(1432L, ((Number) inspection.get("durationMs")).longValue());
        assertEquals(false, inspection.get("degraded"));

        Map<String, Object> stats = map(overview.get("stats"));
        assertEquals(1, stats.get("targetCount"));
        assertEquals(1, ((Number) stats.get("activeIncidents")).intValue());

        List<Object> targets = list(overview.get("targets"));
        assertEquals(1, targets.size());
        Map<String, Object> target = map(targets.get(0));
        assertEquals("cmdb", target.get("name"));
        assertEquals("warning", target.get("status"));
        assertEquals(true, target.get("observable"));
        Map<String, Object> metrics = map(target.get("metrics"));
        assertEquals(0.42, ((Number) metrics.get("cpuUsage")).doubleValue(), 1e-9);
        assertEquals(0.63, ((Number) metrics.get("heapUsage")).doubleValue(), 1e-9);
        Map<String, Object> heapByGen = map(target.get("heapMemoryByGen"));
        assertEquals(1048576.0, ((Number) heapByGen.get("G1 Eden Space")).doubleValue(), 1e-9);

        List<Object> history = list(overview.get("history"));
        assertEquals(1, history.size());
        Map<String, Object> hTarget = map(map(map(history.get(0)).get("targets")).get("cmdb"));
        assertEquals("warning", hTarget.get("status"));
        assertEquals(0.42, ((Number) hTarget.get("cpuUsage")).doubleValue(), 1e-9);

        List<Object> incidents = list(overview.get("incidents"));
        assertEquals(1, incidents.size());
        Map<String, Object> incident = map(incidents.get(0));
        assertEquals("cmdb", incident.get("target"));
        assertEquals("critical", incident.get("severity"));
        assertEquals("NEW", incident.get("status"));
    }

    @Test
    void missingTargetStatusFallsBackToUnknownInsteadOfNormal() {
        Map<String, Object> snapshot = Map.of("targets", Map.of(
                "cmdb", Map.of("error", "prometheus unreachable")));
        service.recordRound(snapshot, "degraded_unknown", 50, true, Map.of());

        Map<String, Object> overview = service.overview();
        Map<String, Object> target = map(list(overview.get("targets")).get(0));
        assertEquals("unknown", target.get("status"));
        assertEquals(false, target.get("observable"));
        assertEquals("prometheus unreachable", target.get("error"));
        assertEquals(true, map(overview.get("inspection")).get("degraded"));
    }

    @Test
    void inspectingFlagTracksRoundLifecycle() {
        service.inspectionStarted();
        assertEquals(true, map(service.overview().get("inspection")).get("inspecting"));
        service.inspectionFinished();
        assertEquals(false, map(service.overview().get("inspection")).get("inspecting"));
    }

    @Test
    void historyIsBoundedToLimit() {
        for (int i = 0; i < OpsDashboardService.HISTORY_LIMIT + 7; i++) {
            service.recordRound(sampleSnapshot(), "normal", 100 + i, false, Map.of("cmdb", "normal"));
        }
        List<Object> history = list(service.overview().get("history"));
        assertEquals(OpsDashboardService.HISTORY_LIMIT, history.size());
        Map<String, Object> last = map(history.get(history.size() - 1));
        assertEquals(100L + OpsDashboardService.HISTORY_LIMIT + 6, ((Number) last.get("durationMs")).longValue());
    }

    @Test
    void incidentListIsReadOnlyAndOrdersActiveAndSeverityFirst() {
        incidentStore.recordOrUpdate("WARNING|APP=cmdb;HIGH_CPU=95;", "warning",
                "CPU 偏高", "CPU 负载高", "观察");
        incidentStore.recordOrUpdate("CRITICAL|APP=aiops-copilot;DEADLOCK;BLOCKED=2;", "critical",
                "死锁", "线程阻塞", "排查线程池");
        service.recordRound(sampleSnapshot(), "critical", 800, false, Map.of("cmdb", "critical"));

        List<Object> incidents = list(service.overview().get("incidents"));
        assertEquals(2, incidents.size());
        assertEquals("critical", map(incidents.get(0)).get("severity"));
        assertEquals(2, incidentStore.list().size());
    }

    private static Map<String, Object> sampleSnapshot() {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("cpuUsage", 0.42);
        block.put("heapUsage", 0.63);
        block.put("qpsLast1m", 3.5);
        block.put("maxRequestSeconds", 0.28);
        block.put("blockedThreads", 0.0);
        block.put("gcCountLast5m", 2.0);
        block.put("heapMemoryByGen", Map.of("G1 Eden Space", 1048576.0));
        Map<String, Object> targets = new LinkedHashMap<>();
        targets.put("cmdb", block);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("targets", targets);
        return snapshot;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        assertNotNull(value);
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        assertNotNull(value);
        return (List<Object>) value;
    }
}