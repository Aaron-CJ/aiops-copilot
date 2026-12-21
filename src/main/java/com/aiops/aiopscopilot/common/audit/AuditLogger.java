package com.aiops.aiopscopilot.common.audit;

import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * AI 决策审计日志：独立于业务日志，落盘到 logs/aiops-audit.log（见 logback-spring.xml）。
 * <p>
 * 设计原则：
 * <ol>
 *   <li>不可被 Agent 自身读写——AuditLogger 不暴露任何写接口给工具层，Agent 无法篡改审计记录</li>
 *   <li>结构化文本格式（管道分隔），便于 grep 与后续转 JSON：{@code 时间|级别|类别|字段1=值1|字段2=值2}</li>
 *   <li>记录关键决策点：巡检起止、降级触发、AI 漏报兜底、事件状态变更</li>
 * </ol>
 * <p>
 * 审计 logger 名 {@code com.aiops.aiopscopilot.audit}（additive=false，仅写文件不冒泡控制台），
 * 防止控制台噪音淹没运维同学。
 */
@Component
public class AuditLogger {

    private static final Logger audit = LoggerFactory.getLogger("com.aiops.aiopscopilot.audit");

    /** 巡检开始 */
    public void inspectionStarted() {
        audit.info("巡检|START");
    }

    /** 巡检结束 */
    public void inspectionFinished(String status, long elapsedMs, String fingerprint) {
        audit.info("巡检|END|status={}|elapsedMs={}|fingerprint={}", status, elapsedMs, fingerprint);
    }

    /** LLM 超时降级触发 */
    public void degradedPathTriggered(String reason, long elapsedMs) {
        audit.warn("巡检|DEGRADED|reason={}|elapsedMs={}", reason, elapsedMs);
    }

    /**
     * 巡检进入监控盲区：本轮所有目标的指标都不可观测，既无法判 normal 也无法判故障。
     * <p>
     * 必须独立于普通 degraded：否则运维只会看到 "unknown"，不知道是 Prometheus 挂了
     * 还是模型输出坏了。targets 是快照中的目标总数。
     */
    public void inspectionBlind(String reason, int targets) {
        audit.warn("巡检|BLIND|reason={}|targets={}", reason, targets);
    }

    /**
     * 自动深度诊断被抑制：指标全部不可观测时，r1 拿不到证据，只会烧 CPU 并可能被误当作
     * "深度分析已完成"。记录 SUPPRESSED 而不是 REJECTED——这不是队列/防抖拒绝，而是
     * 保护性拦截，必须能在审计里明确区分。
     */
    public void deepDiagnosisSuppressed(String trigger, String fingerprint, String reason) {
        audit.warn("深度诊断|SUPPRESSED|trigger={}|fingerprint={}|reason={}",
                trigger, fingerprint, reason);
    }

    /** AI 漏报兜底介入（AI 判 normal 但指标超阈值，代码强改 warning/critical）。
     *  带目标名——多目标下审计必须能定位是哪个应用被强改 */
    public void backstopTriggered(String targetName, String aiStatus, String forcedStatus, String metric, double value) {
        audit.warn("巡检|BACKSTOP|target={}|aiStatus={}|forcedStatus={}|metric={}|value={}",
                targetName, aiStatus, forcedStatus, metric, value);
    }

    /** 事件首次发现（NEW） */
    public void incidentNew(String fingerprint, String status, String summary) {
        audit.info("事件|NEW|fingerprint={}|status={}|summary={}", fingerprint, status, summary);
    }

    /** 事件持续中（ACTIVE 心跳） */
    public void incidentActive(String fingerprint, Duration duration) {
        audit.info("事件|ACTIVE|fingerprint={}|durationMin={}", fingerprint, duration.toMinutes());
    }

    /** 事件恢复（RESOLVED） */
    public void incidentResolved(String fingerprint, Duration totalDuration) {
        audit.info("事件|RESOLVED|fingerprint={}|totalDurationMin={}", fingerprint, totalDuration.toMinutes());
    }

    /** 降级路径的阈值判断结果（fallbackByThreshold 产出） */
    public void fallbackResult(String status, String rootCause, Map<String, Object> snapshot) {
        audit.info("巡检|FALLBACK_RESULT|status={}|rootCause={}|snapshot={}", status, rootCause, snapshot);
    }

    /** 深度诊断任务已入队（手动或 4.3 自动升级） */
    public void deepDiagnosisSubmitted(String taskId, String trigger, String fingerprint) {
        audit.info("深度诊断|SUBMITTED|taskId={}|trigger={}|fingerprint={}", taskId, trigger, fingerprint);
    }

    /** 深度诊断任务终态（succeeded/failed） */
    public void deepDiagnosisFinished(String taskId, String trigger, String fingerprint,
                                      String result, long elapsedMs) {
        audit.info("深度诊断|END|taskId={}|trigger={}|fingerprint={}|result={}|elapsedMs={}",
                taskId, trigger, fingerprint, result, elapsedMs);
    }

    /** 深度诊断任务被拒绝（防抖窗口内重复触发 / 队列已满） */
    public void deepDiagnosisRejected(String trigger, String fingerprint, String reason) {
        audit.info("深度诊断|REJECTED|trigger={}|fingerprint={}|reason={}", trigger, fingerprint, reason);
    }

    /** 数据备份完成/失败：dir 是备份目录名，trigger 为 scheduled/manual */
    public void backupFinished(String dir, String trigger, String result) {
        audit.info("备份|FINISHED|dir={}|trigger={}|result={}", dir, trigger, result);
    }

    /** 助手头像等图片资产的配置变更审计 */
    public void configChanged(String domain, String action, String id, String detail) {
        audit.info("配置|CHANGED|domain={}|action={}|id={}|detail={}", domain, action, id, detail);
    }
}
