package com.aiops.aiopscopilot.service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * 自定义业务指标注册器：让 AIOps 系统监控自身的 AI 运行状况。
 * <p>
 * 所有指标通过 {@link MeterRegistry} 注册，自动经 /actuator/prometheus 端点暴露，
 * Prometheus 已在抓取该端点——无需新增任何组件，AI 巡检 Agent 自己也能查这些指标。
 * <p>
 * 指标命名统一以 {@code aiops_} 前缀，与 JVM/HTTP 等框架指标区分。
 */
@Component
public class MetricsService {

    private final MeterRegistry meterRegistry;

    /**
     * 最近一轮巡检的终态快照：供 /api/health/check 直接暴露，避免"Prometheus 挂了 →
     * 指标看不到 → 巡检盲区也没人知道"的观测死循环。只保留最后一轮，重启即清空。
     */
    private final AtomicReference<InspectionSnapshot> lastInspection = new AtomicReference<>();
    private final AtomicReference<String> lastInspectionModel = new AtomicReference<>();
    private final LongAdder aiRequestCount = new LongAdder();
    private final LongAdder modelFallbackCount = new LongAdder();
    private final Map<String, String> lastModelByEndpoint = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> endpointDurationSumMs = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> endpointDurationCount = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> diagnosisFeedbackCounts = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> estimatedTokensByEndpoint = new ConcurrentHashMap<>();

    public MetricsService(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * 记录一次智能巡检结果。
     *
     * @param status     巡检状态：normal / warning / critical / unknown / blind / error / parse_error；
     *                   降级路径（fallbackByThreshold）产出时带 degraded_ 前缀
     *                   （degraded_normal / degraded_warning / degraded_blind / degraded_parse_error 等），
     *                   便于在 Prometheus 中按前缀聚合降级率。blind 表示所有目标指标都不可观测，
     *                   不是"正常"，也不是模型解析失败
     * @param durationMs 巡检耗时（毫秒）
     */
    public void recordInspection(String status, long durationMs) {
        meterRegistry.counter("aiops_inspection_total", "status", status).increment();
        meterRegistry.timer("aiops_inspection_duration_seconds")
                .record(durationMs, TimeUnit.MILLISECONDS);
        lastInspection.set(new InspectionSnapshot(status, Instant.now(), durationMs));
    }

    /**
     * 最近一轮巡检的状态快照（供健康检查展示"当前是不是盲巡"）。
     * <p>
     * 返回普通 Map 而不是内部 record，避免把服务内部结构泄露到 API JSON 契约。
     */
    public Map<String, Object> lastInspection() {
        InspectionSnapshot snapshot = lastInspection.get();
        Map<String, Object> info = new LinkedHashMap<>();
        if (snapshot == null) {
            info.put("status", "UNKNOWN");
            info.put("note", "服务启动后尚未执行巡检");
            return info;
        }
        info.put("status", snapshot.status());
        info.put("timestamp", snapshot.at().toString());
        info.put("durationMs", snapshot.durationMs());
        String model = lastInspectionModel.get();
        if (model != null) {
            info.put("lastModel", model);
        }
        return info;
    }

    /** 记录最近一轮巡检 LLM 实际命中的后端模型（含降级后的远程/本地），供健康检查排障。 */
    public void recordInspectionModel(String model) {
        if (model != null && !model.isBlank()) {
            lastInspectionModel.set(model);
        }
    }

    /**
     * 记录一次模型网关降级事件（远程主→远程备→本地，或远程首包前失败降级）。
     * 通过 Prometheus 指标暴露，便于观察远程免费池限流与本地兜底频率。
     */
    public void recordModelFallback(String channel, String fromModel, String toModel, String reason) {
        meterRegistry.counter("aiops_model_fallback_total",
                "channel", channel, "from", fromModel, "to", toModel, "reason", reason).increment();
        modelFallbackCount.increment();
    }

    /** AI 运行态摘要：供 /api/health/check 暴露请求量、降级次数与各入口最近实际模型。 */
    public Map<String, Object> aiRuntimeSummary() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("aiRequestTotal", aiRequestCount.sum());
        info.put("modelFallbackTotal", modelFallbackCount.sum());
        info.put("lastModelByEndpoint", new LinkedHashMap<>(lastModelByEndpoint));
        Map<String, Long> avgLatency = new LinkedHashMap<>();
        endpointDurationSumMs.forEach((endpoint, sum) -> {
            LongAdder count = endpointDurationCount.get(endpoint);
            if (count != null && count.sum() > 0) {
                avgLatency.put(endpoint, sum.sum() / count.sum());
            }
        });
        info.put("endpointAvgLatencyMs", avgLatency);
        Map<String, Long> feedback = new LinkedHashMap<>();
        diagnosisFeedbackCounts.forEach((verdict, count) -> feedback.put(verdict, count.sum()));
        info.put("diagnosisFeedback", feedback);
        Map<String, Long> tokens = new LinkedHashMap<>();
        estimatedTokensByEndpoint.forEach((endpoint, count) -> tokens.put(endpoint, count.sum()));
        info.put("estimatedTokensByEndpoint", tokens);
        String inspectionModel = lastInspectionModel.get();
        if (inspectionModel != null) {
            info.put("lastInspectionModel", inspectionModel);
        }
        return info;
    }

    /**
     * 记录一次巡检判定中的契约外 status（模型没给出可判定的级别）。
     * <p>
     * 单独计数而非并进 {@link #recordInspection}：recordInspection 是"每轮一条"的轮级指标，
     * 契约外 status 是"每目标一条"的判定级问题，两者口径与聚合方式都不同。
     * <p>
     * 典型成因：模型漏了 status 字段、大小写/空白不一致、或输出 {@code "ok"} 这类契约外措辞。
     * 该指标持续增长 = 模型的输出契约在漂移，需要调 prompt/换模型。
     *
     * @param target 目标名（标签基数受目标列表长度约束，有界）
     */
    public void recordStatusInvalid(String target) {
        meterRegistry.counter("aiops_inspection_status_invalid_total", "target", target).increment();
    }

    /**
     * 记录一次 AI 模型调用。
     *
     * @param model      模型名（如远程 glm-4.7-flash、本地 qwen3:8b/deepseek-r1:8b）
     * @param endpoint   调用来源（如 /api/chat 的 OPS 模式、巡检、RAG）
     * @param durationMs 调用耗时（毫秒）
     */
    public void recordAIRequest(String model, String endpoint, long durationMs) {
        meterRegistry.counter("aiops_ai_request_total",
                "model", model, "endpoint", endpoint).increment();
        meterRegistry.timer("aiops_ai_response_seconds")
                .record(durationMs, TimeUnit.MILLISECONDS);
        aiRequestCount.increment();
        if (model != null && endpoint != null) {
            lastModelByEndpoint.put(endpoint, model);
        }
        if (endpoint != null) {
            endpointDurationSumMs.computeIfAbsent(endpoint, ignored -> new LongAdder()).add(durationMs);
            endpointDurationCount.computeIfAbsent(endpoint, ignored -> new LongAdder()).increment();
        }
    }

    /** 记录一次诊断反馈结论（correct / false_positive / missed / wrong_root_cause / clear）。 */
    public void recordDiagnosisFeedback(String verdict) {
        if (verdict == null || verdict.isBlank()) {
            return;
        }
        meterRegistry.counter("aiops_diagnosis_feedback_total", "verdict", verdict).increment();
        diagnosisFeedbackCounts.computeIfAbsent(verdict, ignored -> new LongAdder()).increment();
    }

    /**
     * 估算一次模型调用的 token 消耗并计数：中文字符 ≈ 1 token，其它字符 ≈ 4 字符 1 token，
     * 属于运营级估算（非计费口径），用于观察巡检/诊断/对话的相对消耗与降级影响。
     */
    public void recordTokenEstimate(String endpoint, String prompt, String completion) {
        if (endpoint == null || endpoint.isBlank()) {
            return;
        }
        long estimate = estimateTokens(prompt) + estimateTokens(completion);
        if (estimate <= 0) {
            return;
        }
        meterRegistry.counter("aiops_estimated_tokens_total", "endpoint", endpoint).increment(estimate);
        estimatedTokensByEndpoint.computeIfAbsent(endpoint, ignored -> new LongAdder()).add(estimate);
    }

    private static long estimateTokens(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        long cjk = text.codePoints().filter(cp -> cp >= 0x2E80).count();
        long other = Math.max(0, text.length() - cjk);
        return cjk + (other + 3) / 4;
    }

    /**
     * 记录一次 RAG 知识库检索。
     *
     * @param hit        是否命中（检索到相关片段）
     * @param chunkCount 实际拼入上下文的片段数（候选经空白剔除/超长截断后可能少于候选数）
     * @param durationMs 检索耗时（毫秒）
     */
    public void recordRAGRetrieval(boolean hit, int chunkCount, long durationMs) {
        meterRegistry.counter("aiops_rag_retrieval_total",
                "result", hit ? "hit" : "miss").increment();
        meterRegistry.summary("aiops_rag_retrieval_chunks").record(chunkCount);
        meterRegistry.timer("aiops_rag_retrieval_seconds")
                .record(durationMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 记录一次深度诊断任务终态（DiagnosisService worker 完成/失败一个任务时调用）。
     *
     * @param trigger    升级触发原因（manual / parse_fail / low_confidence / persistent / critical_write）
     * @param result     终态：succeeded / failed
     * @param durationMs 任务耗时（毫秒，worker 开始处理到终态，含 Prompt 构建）
     */
    public void recordDiagnosis(String trigger, String result, long durationMs) {
        meterRegistry.counter("aiops_diagnosis_total",
                "trigger", trigger, "result", result).increment();
        meterRegistry.timer("aiops_diagnosis_duration_seconds")
                .record(durationMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 记录一次深度诊断提交被拒。
     *
     * @param trigger 升级触发原因
     * @param reason  拒绝原因：dedup_window_or_inflight（防抖）/ queue_full（队列满）/ manual_reserved_for_auto（保留给自动升级）
     */
    public void recordDiagnosisRejected(String trigger, String reason) {
        meterRegistry.counter("aiops_diagnosis_rejected_total",
                "trigger", trigger, "reason", reason).increment();
    }

    /**
     * 记录一次自动深度诊断因"指标全部不可观测"被保护性抑制。
     * <p>
     * 与 {@link #recordDiagnosisRejected} 分开计数：拒绝是队列/防抖等流量控制，
     * 抑制是"没有证据、不该让 r1 烧 CPU"的语义保护。两者混在同一标签里会让
     * 运维误以为队列配置有问题。
     *
     * @param trigger 升级触发原因
     * @param reason  抑制原因（当前固定为 metrics_unobservable）
     */
    public void recordDiagnosisSuppressed(String trigger, String reason) {
        meterRegistry.counter("aiops_diagnosis_suppressed_total",
                "trigger", trigger, "reason", reason).increment();
    }

    /** 最近一轮巡检快照（内部不可变值对象） */
    private record InspectionSnapshot(String status, Instant at, long durationMs) {
    }
}
