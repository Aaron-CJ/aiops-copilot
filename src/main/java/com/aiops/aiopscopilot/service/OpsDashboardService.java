package com.aiops.aiopscopilot.service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.aiops.aiopscopilot.service.IncidentStore.Incident;
import com.aiops.aiopscopilot.service.IncidentStore.IncidentStatus;

/**
 * 巡检遥测缓存：把 {@link OpsScheduler} 每轮采集到的指标快照与判定结果留在内存，
 * 供前端「数据实时看板」直接读取，不再重复请求 Prometheus / LLM。
 * <p>
 * 设计要点：
 * <ul>
 *   <li>只保留最近 {@value #HISTORY_LIMIT} 轮（约 1 小时）历史，重启清零；</li>
 *   <li>快照在采集完成、LLM 判定开始前就写入 {@link #recordSnapshot(Map)}，因此巡检进行中
 *       看板也能看到最新指标；</li>
 *   <li>读接口只做内存聚合，不触发任何外部 IO，前端可放心每 10 秒轮询。</li>
 * </ul>
 */
@Component
public class OpsDashboardService {

    /** 趋势历史保留轮数：60 轮 ≈ 1 小时（每轮 fixedDelay 60 秒 + 判定耗时） */
    static final int HISTORY_LIMIT = 60;
    /** 看板最多返回的巡检事件条数 */
    static final int INCIDENT_LIMIT = 12;
    /** 巡检调度周期（秒），与 OpsScheduler @Scheduled(fixedDelay = 60_000) 保持一致 */
    static final int INTERVAL_SECONDS = 60;

    private final IncidentStore incidentStore;
    private final Object historyLock = new Object();
    private final Deque<Round> history = new ArrayDeque<>();

    private volatile Map<String, Object> latestSnapshot;
    private volatile Instant snapshotAt;
    private volatile Round latestRound;
    private volatile boolean inspecting;
    private volatile Instant inspectionStartedAt;

    public OpsDashboardService(IncidentStore incidentStore) {
        this.incidentStore = incidentStore;
    }

    /** 一轮巡检开始（LLM 判定或阈值兜底进行中） */
    public void inspectionStarted() {
        this.inspecting = true;
        this.inspectionStartedAt = Instant.now();
    }

    /** 一轮巡检结束（无论成功、降级还是异常） */
    public void inspectionFinished() {
        this.inspecting = false;
        this.inspectionStartedAt = null;
    }

    /**
     * 记录刚采集完成的指标快照。LLM 判定尚未完成时，看板先展示这份最新指标；
     * 目标状态沿用上一轮已完成的判定，并在 inspection.inspecting 中如实标记轮次仍在进行。
     */
    public void recordSnapshot(Map<String, Object> snapshot) {
        if (snapshot == null) {
            return;
        }
        this.latestSnapshot = snapshot;
        this.snapshotAt = Instant.now();
    }

    /**
     * 记录一轮完整巡检结果：写入最近一轮状态，并追加到趋势历史（有界）。
     *
     * @param snapshot       本轮使用的指标快照（null 时沿用最近一份快照）
     * @param status         轮级状态（normal / warning / critical / degraded_* / blind / error ...）
     * @param durationMs     本轮耗时（毫秒）
     * @param degraded       是否走了阈值兜底/降级路径
     * @param targetStatuses 目标名 → 判定状态；缺失的目标记为 unknown（不会误显示为正常）
     */
    public void recordRound(Map<String, Object> snapshot, String status, long durationMs,
                            boolean degraded, Map<String, String> targetStatuses) {
        if (snapshot != null) {
            recordSnapshot(snapshot);
        }
        Map<String, Object> raw = snapshot != null ? snapshot : latestSnapshot;
        Map<String, String> statuses = targetStatuses == null ? Map.of() : targetStatuses;
        Map<String, TargetState> targets = parseTargets(raw, statuses, status);
        Round round = new Round(Instant.now(), status == null ? "unknown" : status,
                Math.max(0, durationMs), degraded, targets);
        synchronized (historyLock) {
            this.latestRound = round;
            history.addLast(round);
            while (history.size() > HISTORY_LIMIT) {
                history.removeFirst();
            }
        }
    }

    /**
     * 看板聚合视图：所有数据都来自内存，无外部调用。
     * 响应字段保持 Map / List / 基本类型，避免前端受 Jackson 配置差异影响。
     */
    public Map<String, Object> overview() {
        Round round = latestRound;
        Map<String, Object> snapshot = latestSnapshot;
        Map<String, String> latestStatuses = new LinkedHashMap<>();
        if (round != null) {
            round.targets().forEach((name, t) -> latestStatuses.put(name, t.status()));
        }
        Map<String, TargetState> currentTargets = parseTargets(snapshot, latestStatuses, round == null ? null : round.status());

        List<Incident> incidents = incidentList();
        long activeIncidents = incidents.stream().filter(i -> i.status() != IncidentStatus.RESOLVED).count();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", Instant.now().toString());

        Map<String, Object> inspection = new LinkedHashMap<>();
        inspection.put("status", round == null ? "PENDING" : round.status());
        inspection.put("timestamp", round == null ? null : round.at().toString());
        inspection.put("durationMs", round == null ? null : round.durationMs());
        inspection.put("degraded", round != null && round.degraded());
        inspection.put("inspecting", inspecting);
        inspection.put("startedAt", inspecting && inspectionStartedAt != null ? inspectionStartedAt.toString() : null);
        inspection.put("snapshotAt", snapshotAt == null ? null : snapshotAt.toString());
        inspection.put("intervalSeconds", INTERVAL_SECONDS);
        out.put("inspection", inspection);

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("targetCount", currentTargets.size());
        stats.put("activeIncidents", activeIncidents);
        stats.put("totalIncidents", incidents.size());
        out.put("stats", stats);

        List<Map<String, Object>> targetList = new ArrayList<>();
        for (TargetState t : currentTargets.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", t.name());
            item.put("status", t.status());
            item.put("observable", t.observable());
            item.put("error", t.error());
            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("cpuUsage", t.cpuUsage());
            metrics.put("heapUsage", t.heapUsage());
            metrics.put("qpsLast1m", t.qpsLast1m());
            metrics.put("maxRequestSeconds", t.maxRequestSeconds());
            metrics.put("blockedThreads", t.blockedThreads());
            metrics.put("gcCountLast5m", t.gcCountLast5m());
            item.put("metrics", metrics);
            item.put("heapMemoryByGen", t.heapMemoryByGen());
            targetList.add(item);
        }
        out.put("targets", targetList);

        List<Map<String, Object>> historyList = new ArrayList<>();
        synchronized (historyLock) {
            for (Round r : history) {
                Map<String, Object> h = new LinkedHashMap<>();
                h.put("at", r.at().toString());
                h.put("status", r.status());
                h.put("durationMs", r.durationMs());
                h.put("degraded", r.degraded());
                Map<String, Object> targetHistory = new LinkedHashMap<>();
                for (TargetState t : r.targets().values()) {
                    Map<String, Object> ht = new LinkedHashMap<>();
                    ht.put("status", t.status());
                    ht.put("cpuUsage", t.cpuUsage());
                    ht.put("heapUsage", t.heapUsage());
                    ht.put("qpsLast1m", t.qpsLast1m());
                    ht.put("maxRequestSeconds", t.maxRequestSeconds());
                    ht.put("blockedThreads", t.blockedThreads());
                    ht.put("gcCountLast5m", t.gcCountLast5m());
                    ht.put("observable", t.observable());
                    targetHistory.put(t.name(), ht);
                }
                h.put("targets", targetHistory);
                historyList.add(h);
            }
        }
        out.put("history", historyList);

        List<Map<String, Object>> incidentList = new ArrayList<>();
        for (Incident inc : incidents) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("fingerprint", inc.fingerprint());
            item.put("target", IncidentStore.targetOf(inc.fingerprint()));
            item.put("severity", inc.severity());
            item.put("status", inc.status().name());
            item.put("summary", inc.summary());
            item.put("rootCause", inc.rootCause());
            item.put("suggestion", inc.suggestion());
            item.put("firstSeen", inc.firstSeen().toString());
            item.put("lastSeen", inc.lastSeen().toString());
            item.put("durationSeconds", Math.max(0, Duration.between(inc.firstSeen(), inc.lastSeen()).getSeconds()));
            incidentList.add(item);
        }
        out.put("incidents", incidentList);
        return out;
    }

    private List<Incident> incidentList() {
        if (incidentStore == null) {
            return List.of();
        }
        List<Incident> list = new ArrayList<>(incidentStore.list());
        // 活跃事件优先、严重级别高优先、最近发生优先
        list.sort(Comparator
                .comparingInt((Incident i) -> i.status() == IncidentStatus.RESOLVED ? 1 : 0)
                .thenComparingInt(i -> severityRank(i.severity()))
                .thenComparing(Incident::lastSeen, Comparator.reverseOrder()));
        return list.size() > INCIDENT_LIMIT ? list.subList(0, INCIDENT_LIMIT) : list;
    }

    private static int severityRank(String severity) {
        String s = severity == null ? "" : severity.toLowerCase(Locale.ROOT);
        return switch (s) {
            case "critical" -> 0;
            case "warning" -> 1;
            default -> 2;
        };
    }

    /** 把原始快照块解析为看板目标列表；statuses 中缺失的目标状态按轮级状态兜底 */
    private static Map<String, TargetState> parseTargets(Map<String, Object> snapshot,
                                                         Map<String, String> statuses,
                                                         String roundStatus) {
        Map<String, TargetState> out = new LinkedHashMap<>();
        if (snapshot == null || !(snapshot.get("targets") instanceof Map<?, ?> rawTargets)) {
            return out;
        }
        for (Map.Entry<?, ?> entry : rawTargets.entrySet()) {
            String name = String.valueOf(entry.getKey());
            Map<String, Object> block = entry.getValue() instanceof Map<?, ?> m ? castMap(m) : Map.of();
            String status = statuses != null && statuses.get(name) != null
                    ? statuses.get(name) : fallbackTargetStatus(roundStatus);
            out.put(name, parseTarget(name, block, status));
        }
        return out;
    }

    private static String fallbackTargetStatus(String roundStatus) {
        if (roundStatus == null) {
            return "unknown";
        }
        String s = roundStatus.toLowerCase(Locale.ROOT);
        if (s.endsWith("normal") || s.endsWith("warning") || s.endsWith("critical") || s.endsWith("unknown")) {
            int idx = s.lastIndexOf('_');
            return idx >= 0 ? s.substring(idx + 1) : s;
        }
        return "unknown";
    }

    private static TargetState parseTarget(String name, Map<String, Object> block, String status) {
        String error = block.get("error") == null ? null : String.valueOf(block.get("error"));
        boolean observable = !MetricsObservability.isBlockUnobservable(block);
        Map<String, Double> heapByGen = new LinkedHashMap<>();
        if (block.get("heapMemoryByGen") instanceof Map<?, ?> rawHeap) {
            for (Map.Entry<?, ?> e : rawHeap.entrySet()) {
                if (e.getValue() instanceof Number n) {
                    heapByGen.put(String.valueOf(e.getKey()), n.doubleValue());
                }
            }
        }
        return new TargetState(name, status == null ? "unknown" : status, observable, error,
                asDouble(block.get("cpuUsage")),
                asDouble(block.get("heapUsage")),
                asDouble(block.get("qpsLast1m")),
                asDouble(block.get("maxRequestSeconds")),
                asDouble(block.get("blockedThreads")),
                asDouble(block.get("gcCountLast5m")),
                heapByGen);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private static double asDouble(Object v) {
        return v instanceof Number n ? n.doubleValue() : -1;
    }

    private record TargetState(String name, String status, boolean observable, String error,
                               double cpuUsage, double heapUsage, double qpsLast1m,
                               double maxRequestSeconds, double blockedThreads,
                               double gcCountLast5m, Map<String, Double> heapMemoryByGen) {
    }

    private record Round(Instant at, String status, long durationMs, boolean degraded,
                         Map<String, TargetState> targets) {
    }
}