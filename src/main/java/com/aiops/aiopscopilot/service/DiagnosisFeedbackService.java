package com.aiops.aiopscopilot.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.aiops.aiopscopilot.common.exception.BusinessException;
import com.aiops.aiopscopilot.service.AiopsStatePersistence.FeedbackRecord;

/**
 * 诊断反馈评估闭环：记录运维对诊断结果的“正确 / 误报 / 漏报 / 根因不准”标记，
 * 汇总用于模型与阈值迭代。单用户分支落本地 JSON 快照，写失败不影响主流程。
 */
@Service
public class DiagnosisFeedbackService {

    public static final Set<String> VERDICTS =
            Set.of("correct", "false_positive", "missed", "wrong_root_cause", "clear");

    private final List<FeedbackRecord> records = new ArrayList<>();
    private volatile AiopsStatePersistence persistence;
    private volatile MetricsService metrics;

    @Autowired(required = false)
    void setMetrics(MetricsService metrics) {
        this.metrics = metrics;
    }

    @Autowired(required = false)
    void setPersistence(AiopsStatePersistence persistence) {
        this.persistence = persistence;
        synchronized (records) {
            records.addAll(persistence.loadFeedbacks());
        }
    }

    public synchronized FeedbackRecord record(String taskId, String verdict, String note) {
        if (verdict == null || !VERDICTS.contains(verdict)) {
            throw new BusinessException(400, "不支持的反馈结论: " + verdict);
        }
        FeedbackRecord item = new FeedbackRecord(taskId, verdict,
                note == null ? "" : note.trim(), Instant.now().toString(), "local");
        synchronized (records) {
            records.add(item);
            AiopsStatePersistence p = persistence;
            if (p != null) {
                p.saveFeedbacks(records);
            }
        }
        MetricsService m = metrics;
        if (m != null) {
            m.recordDiagnosisFeedback(verdict);
        }
        return item;
    }

    public Map<String, Object> summary() {
        List<FeedbackRecord> snapshot;
        synchronized (records) {
            snapshot = List.copyOf(records);
        }
        Map<String, Long> byVerdict = new LinkedHashMap<>();
        for (String verdict : List.of("correct", "false_positive", "missed", "wrong_root_cause", "clear")) {
            byVerdict.put(verdict, snapshot.stream().filter(r -> verdict.equals(r.verdict())).count());
        }
        List<FeedbackRecord> recent = new ArrayList<>(snapshot);
        recent.sort((a, b) -> b.createdAt().compareTo(a.createdAt()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", snapshot.size());
        out.put("byVerdict", byVerdict);
        out.put("recent", recent.stream().limit(20).toList());
        return out;
    }
}