package com.aiops.aiopscopilot.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.aiops.aiopscopilot.common.exception.BusinessException;
import com.aiops.aiopscopilot.service.AiopsStatePersistence.FeedbackRecord;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.*;

/**
 * DiagnosisFeedbackService 纯单测：结论校验、持久化/指标副作用、汇总统计与最近 20 条截断。
 */
class DiagnosisFeedbackServiceTest {

    private AiopsStatePersistence persistence;
    private MetricsService metrics;
    private DiagnosisFeedbackService service;

    @BeforeEach
    void setUp() {
        persistence = mock(AiopsStatePersistence.class);
        metrics = mock(MetricsService.class);
        when(persistence.loadFeedbacks()).thenReturn(List.of());
        service = new DiagnosisFeedbackService();
        service.setPersistence(persistence);
        service.setMetrics(metrics);
    }

    @Test
    void invalidVerdictIsRejectedWith400() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.record("t1", "unknown", "x"));
        assertEquals(400, ex.getCode());
        assertEquals("不支持的反馈结论: unknown", ex.getMessage());
        verify(persistence, never()).saveFeedbacks(anyCollection());
    }

    @Test
    void recordNormalizesNotePersistsAndCountsMetric() {
        FeedbackRecord saved = service.record("t1", "correct", "  根因准确  ");

        assertEquals("t1", saved.taskId());
        assertEquals("correct", saved.verdict());
        assertEquals("根因准确", saved.note());
        assertEquals("local", saved.actor());
        assertNotNull(Instant.parse(saved.createdAt()));
        verify(persistence).saveFeedbacks(anyCollection());
        verify(metrics).recordDiagnosisFeedback("correct");
    }

    @Test
    void summaryCountsAllVerdictsAndCapsRecentAt20() {
        for (int i = 0; i < 22; i++) {
            service.record("t" + i, i % 2 == 0 ? "correct" : "missed", "");
        }
        service.record("t-last", "wrong_root_cause", "归因偏差");
        service.record("t-clear", "clear", null);

        Map<String, Object> summary = service.summary();

        assertEquals(24, summary.get("total"));
        @SuppressWarnings("unchecked")
        Map<String, Long> byVerdict = (Map<String, Long>) summary.get("byVerdict");
        assertEquals(11L, byVerdict.get("correct"));
        assertEquals(11L, byVerdict.get("missed"));
        assertEquals(0L, byVerdict.get("false_positive"));
        assertEquals(1L, byVerdict.get("wrong_root_cause"));
        assertEquals(1L, byVerdict.get("clear"));
        assertEquals(5, byVerdict.size());
        @SuppressWarnings("unchecked")
        List<FeedbackRecord> recent = (List<FeedbackRecord>) summary.get("recent");
        assertEquals(20, recent.size());
    }

    @Test
    void attachingPersistenceLoadsExistingRecords() {
        List<FeedbackRecord> existing = new ArrayList<>();
        existing.add(new FeedbackRecord("old", "false_positive", "噪声",
                "2026-12-21T00:00:00Z", "local"));
        when(persistence.loadFeedbacks()).thenReturn(existing);

        DiagnosisFeedbackService reloaded = new DiagnosisFeedbackService();
        reloaded.setPersistence(persistence);

        assertEquals(1, reloaded.summary().get("total"));
        reloaded.record("new", "correct", "");
        verify(persistence).saveFeedbacks(anyCollection());
    }
}