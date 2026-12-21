package com.aiops.aiopscopilot.service;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.aiops.aiopscopilot.common.audit.AuditLogger;
import com.aiops.aiopscopilot.service.chat.InteractiveTraffic;
import com.aiops.aiopscopilot.service.diagnosis.DiagnosisService;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/**
 * 巡检前置闸的回归测试：Prometheus 全挂、所有目标指标都是 -1 时，必须在调用 qwen 之前
 * 就走降级路径，否则每分钟 45 秒的 CPU 推理 + 连续 parse_fail 会把 r1 再次拉起来。
 * <p>
 * 这里直接调用生产的 {@link OpsScheduler#runInspection()}，验证的不是"某分支能跑"，
 * 而是"根本没有走到模型/深度诊断"。
 */
class OpsSchedulerBlindPreflightTest {

    private static final String SELF = "aiops-copilot";
    private static final Map<String, Object> ALL_UNKNOWN = Map.of(
            "cpuUsage", -1.0, "blockedThreads", -1.0, "heapUsage", -1.0,
            "qpsLast1m", -1.0, "gcCountLast5m", -1.0, "maxRequestSeconds", -1.0);

    @Test
    void allTargetsUnobservableSkipsQwenAndRecordsBlind() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MetricsService metrics = new MetricsService(registry);
        SnapshotCollector collector = mock(SnapshotCollector.class);
        when(collector.collect()).thenReturn(Map.of("targets", Map.of(SELF, ALL_UNKNOWN)));
        DiagnosisService diagnosis = mock(DiagnosisService.class);
        OpsAlertReporter reporter = mock(OpsAlertReporter.class);

        OpsScheduler scheduler = new OpsScheduler(null, collector, reporter, metrics,
                new IncidentStore(), new AuditLogger(), diagnosis, 45, new InteractiveTraffic(0));

        scheduler.runInspection();

        assertEquals(1.0, registry.get("aiops_inspection_total")
                .tag("status", "degraded_blind").counter().count(),
                "全 -1 快照必须收敛为 degraded_blind，而不是 parse_error/normal");
        assertEquals("degraded_blind", metrics.lastInspection().get("status"));
        // 前置闸必须在 diagnosisService.hasInflightTask() / 交互让路 / LLM 调用之前短路；
        // 这里用"从未查询在途状态"证明没有走到后续路径
        verify(diagnosis, never()).hasInflightTask();
        verify(reporter, never()).report(anyString(), anyString(), anyString(),
                anyString(), anyString(), any(), any());
    }
}
