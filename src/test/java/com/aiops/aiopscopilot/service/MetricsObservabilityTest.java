package com.aiops.aiopscopilot.service;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 可观测性判定边界：这是"指标全 -1 时不自动升级 r1"的唯一口径，必须锁住三件事：
 * <ol>
 *   <li>全部目标都不可观测 → true（拦截自动升级/调用 LLM）；</li>
 *   <li>只要有一个目标还有任何一项可用指标 → false（局部数据仍值得分析）；</li>
 *   <li>非生产快照形态（没有 targets 键）→ false，避免把单测/其他调用方的简化快照误拦。</li>
 * </ol>
 */
class MetricsObservabilityTest {

    private static final Map<String, Object> ALL_UNKNOWN = Map.of(
            "cpuUsage", -1.0, "blockedThreads", -1.0, "heapUsage", -1.0,
            "qpsLast1m", -1.0, "gcCountLast5m", -1.0);

    @Test
    void errorBlockAndEmptyBlockAreUnobservable() {
        assertTrue(MetricsObservability.isBlockUnobservable(Map.of("error", "Prometheus down")));
        assertTrue(MetricsObservability.isBlockUnobservable(Map.of()));
    }

    @Test
    void allFiveThresholdMetricsAtSentinelAreUnobservable() {
        assertTrue(MetricsObservability.isBlockUnobservable(ALL_UNKNOWN));
    }

    @Test
    void oneUsableMetricMakesBlockObservable() {
        Map<String, Object> oneUsable = new LinkedHashMap<>(ALL_UNKNOWN);
        oneUsable.put("cpuUsage", 0.1);
        assertFalse(MetricsObservability.isBlockUnobservable(oneUsable),
                "只要 CPU 有真实读数，就不能说整块不可观测");
    }

    @Test
    void allTargetsUnobservableMakesWholeSnapshotBlind() {
        Map<String, Object> targets = new LinkedHashMap<>();
        targets.put("app-a", ALL_UNKNOWN);
        targets.put("app-b", Map.of("error", "query failed"));
        assertTrue(MetricsObservability.isSnapshotUnobservable(Map.of("targets", targets)));
    }

    @Test
    void oneObservableTargetKeepsSnapshotAnalyzable() {
        Map<String, Object> targets = new LinkedHashMap<>();
        targets.put("app-a", ALL_UNKNOWN);
        targets.put("app-b", Map.of("cpuUsage", 0.1, "qpsLast1m", 5.0));
        assertFalse(MetricsObservability.isSnapshotUnobservable(Map.of("targets", targets)),
                "局部目标有数据时仍应允许深度分析，不能一刀切拦截");
    }

    @Test
    void nonProductionSnapshotShapeIsNotTreatedAsBlind() {
        assertFalse(MetricsObservability.isSnapshotUnobservable(Map.of()));
        assertFalse(MetricsObservability.isSnapshotUnobservable(Map.of("cpuUsage", -1.0)),
                "没有 targets 结构的简化快照不应当触发生产拦截");
        assertFalse(MetricsObservability.isSnapshotUnobservable(null));
    }
}
