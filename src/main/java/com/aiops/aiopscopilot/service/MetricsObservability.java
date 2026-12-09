package com.aiops.aiopscopilot.service;

import java.util.Map;

/**
 * 巡检快照的可观测性判定（唯一口径）。
 * <p>
 * 背景：Prometheus 不可达或查询失败时，快照会变成 error 块或一份所有阈值指标都是
 * {@code -1} 哨兵的块。此时快通道模型没有任何证据可判：把它当 normal 会误归档故障，
 * 把它当异常会凭空误报；正确处置只能是 unknown/blind。
 * <p>
 * 本类把"块/整轮快照是否完全不可观测"抽成共享规则，供三处复用：
 * <ul>
 *   <li>{@code OpsScheduler}：AI 判定后的可观测性闸门、阈值兜底闸门、深度升级前的预检；</li>
 *   <li>{@code DiagnosisService}：自动升级的最后一道保险，防止其他调用方绕过巡检预检；</li>
 *   <li>测试：与生产共用同一判定，避免两套实现漂移。</li>
 * </ul>
 * <p>
 * 注意：缺少 {@code targets} 结构的快照不判为"不可观测"（返回 false）——这类快照不是巡检
 * 采集器的生产形态（例如单测里构造的简化快照），贸然拦截会把合法调用挡掉。生产快照由
 * {@code SnapshotCollector} 固定生成 {@code {"targets":{...}}}。
 */
public final class MetricsObservability {

    private MetricsObservability() {
    }

    /**
     * 单个目标块是否完全不可观测：error 块、空块，或 5 个阈值指标全部为 -1 哨兵。
     * <p>
     * 与历史 {@code OpsScheduler.isUnobservableMetrics} 同一口径；只认明确的哨兵/错误，
     * 不把"字段缺失"当成 -1——{@link #asDouble(Object)} 对非数字确实返回 -1，这与
     * 采集器的哨兵语义一致。
     */
    public static boolean isBlockUnobservable(Map<String, Object> block) {
        if (block == null || block.isEmpty() || block.containsKey("error")) {
            return true;
        }
        return asDouble(block.get("cpuUsage")) < 0
                && asDouble(block.get("blockedThreads")) < 0
                && asDouble(block.get("heapUsage")) < 0
                && asDouble(block.get("qpsLast1m")) < 0
                && asDouble(block.get("gcCountLast5m")) < 0;
    }

    /**
     * 整轮快照是否所有目标都不可观测。
     * <p>
     * 只要有一个目标还有可用指标，就不能拦截自动升级——局部数据仍可能支持深度分析，
     * 缺数据的目标会在路由层单独判 unknown，不影响该目标的存量事件。
     */
    public static boolean isSnapshotUnobservable(Map<String, Object> snapshot) {
        if (snapshot == null) {
            return false;
        }
        if (!(snapshot.get("targets") instanceof Map<?, ?> targets)) {
            return false;
        }
        if (targets.isEmpty()) {
            return true;
        }
        for (Object value : targets.values()) {
            if (!isBlockUnobservable(blockValue(value))) {
                return false;
            }
        }
        return true;
    }

    /** 返回快照中的目标块；非 Map 按空块处理（与 OpsScheduler 的 blockValue 同义） */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> blockValue(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    /** 把指标值安全转为 double；非数字或 null 返回 -1（与指标拉取失败的哨兵值一致） */
    private static double asDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        return -1;
    }
}
