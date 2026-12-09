package com.aiops.aiopscopilot.service;

import java.util.concurrent.TimeUnit;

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
     * @param model      模型名（如 qwen3:8b、deepseek-r1:8b）
     * @param endpoint   调用来源（如 /api/agent/ops、巡检、/api/ai/rag、/api/ai/rag/stream）
     * @param durationMs 调用耗时（毫秒）
     */
    public void recordAIRequest(String model, String endpoint, long durationMs) {
        meterRegistry.counter("aiops_ai_request_total",
                "model", model, "endpoint", endpoint).increment();
        meterRegistry.timer("aiops_ai_response_seconds")
                .record(durationMs, TimeUnit.MILLISECONDS);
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
}
