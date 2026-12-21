package com.aiops.aiopscopilot.service;

import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 可选外部观测源接入：Alertmanager（活跃告警）、Loki（就绪探针 + 最近错误日志）、
 * Tempo（就绪探针 + 最近链路）、可选发布变更清单。地址留空即禁用；未配置时不发任何网络请求。
 * 只做只读接入，不承载告警推送。
 */
@Service
public class ObservabilitySourcesService {

    private static final Logger log = LoggerFactory.getLogger(ObservabilitySourcesService.class);

    private final RestClient restClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String alertmanagerUrl;
    private final String lokiUrl;
    private final String tempoUrl;
    private final String changesUrl;
    private final long cacheSeconds;
    private volatile Map<String, Object> statusCache = Map.of();
    private volatile List<Map<String, Object>> alertsCache = List.of();
    private volatile List<Map<String, Object>> logsCache = List.of();
    private volatile List<Map<String, Object>> tracesCache = List.of();
    private volatile List<Map<String, Object>> changesCache = List.of();
    private volatile Instant checkedAt = Instant.EPOCH;

    public ObservabilitySourcesService(
            @Value("${aiops.observability.alertmanager-url:}") String alertmanagerUrl,
            @Value("${aiops.observability.loki-url:}") String lokiUrl,
            @Value("${aiops.observability.tempo-url:}") String tempoUrl,
            @Value("${aiops.observability.changes-url:}") String changesUrl,
            @Value("${aiops.observability.cache-seconds:15}") long cacheSeconds) {
        this.alertmanagerUrl = trimSlash(alertmanagerUrl);
        this.lokiUrl = trimSlash(lokiUrl);
        this.tempoUrl = trimSlash(tempoUrl);
        this.changesUrl = trimSlash(changesUrl);
        this.cacheSeconds = Math.max(2, cacheSeconds);
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(3));
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public Map<String, Object> summary() {
        refreshIfNeeded();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sources", statusCache);
        out.put("activeAlerts", alertsCache);
        out.put("recentLogs", logsCache);
        out.put("recentTraces", tracesCache);
        out.put("recentChanges", changesCache);
        out.put("checkedAt", checkedAt.toString());
        return out;
    }

    private void refreshIfNeeded() {
        if (Instant.now().isBefore(checkedAt.plusSeconds(cacheSeconds))) {
            return;
        }
        synchronized (this) {
            if (Instant.now().isBefore(checkedAt.plusSeconds(cacheSeconds))) {
                return;
            }
            Map<String, Object> sources = new LinkedHashMap<>();
            sources.put("alertmanager", probe("alertmanager", alertmanagerUrl, "/-/healthy"));
            sources.put("loki", probe("loki", lokiUrl, "/ready"));
            sources.put("tempo", probe("tempo", tempoUrl, "/ready"));
            alertsCache = alertmanagerUrl.isBlank() ? List.of() : fetchAlerts();
            logsCache = lokiUrl.isBlank() ? List.of() : fetchLokiErrors();
            tracesCache = tempoUrl.isBlank() ? List.of() : fetchTempoTraces();
            changesCache = changesUrl.isBlank() ? List.of() : fetchChanges();
            statusCache = sources;
            checkedAt = Instant.now();
        }
    }

    private Map<String, Object> probe(String name, String baseUrl, String path) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("enabled", !baseUrl.isBlank());
        if (baseUrl.isBlank()) {
            item.put("status", "DISABLED");
            return item;
        }
        try {
            restClient.get().uri(baseUrl + path).retrieve().toBodilessEntity();
            item.put("status", "UP");
        } catch (Exception e) {
            item.put("status", "DOWN");
            item.put("error", abbreviate(e.getMessage()));
            log.debug("[ObservabilitySources] {} 探测失败：{}", name, e.toString());
        }
        return item;
    }

    private List<Map<String, Object>> fetchAlerts() {
        try {
            String body = restClient.get()
                    .uri(alertmanagerUrl + "/api/v2/alerts?active=true&silenced=false&inhibited=false")
                    .retrieve()
                    .body(String.class);
            if (body == null || body.isBlank()) {
                return List.of();
            }
            JsonNode root = objectMapper.readTree(body);
            List<Map<String, Object>> alerts = new ArrayList<>();
            for (JsonNode alert : root) {
                Map<String, Object> item = new LinkedHashMap<>();
                JsonNode labels = alert.path("labels");
                JsonNode annotations = alert.path("annotations");
                item.put("alertname", labels.path("alertname").asString(""));
                item.put("severity", labels.path("severity").asString("warning"));
                item.put("instance", labels.path("instance").asString(""));
                item.put("summary", annotations.path("summary").asString(""));
                item.put("startsAt", alert.path("startsAt").asString(""));
                item.put("state", alert.path("status").path("state").asString("active"));
                item.put("fingerprint", alert.path("fingerprint").asString(""));
                alerts.add(item);
                if (alerts.size() >= 20) {
                    break;
                }
            }
            return alerts;
        } catch (Exception e) {
            log.warn("[ObservabilitySources] 读取 Alertmanager 活跃告警失败：{}", e.toString());
            return List.of();
        }
    }

    private List<Map<String, Object>> fetchLokiErrors() {
        try {
            String query = URLEncoder.encode("{app=~\".+\"} |= \"error\"", StandardCharsets.UTF_8);
            String url = lokiUrl + "/loki/api/v1/query_range?query=" + query
                    + "&limit=15&direction=backward&since=15m";
            String body = restClient.get().uri(url).retrieve().body(String.class);
            if (body == null || body.isBlank()) {
                return List.of();
            }
            JsonNode result = objectMapper.readTree(body).path("data").path("result");
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode stream : result) {
                String app = stream.path("stream").path("app").asString("");
                for (JsonNode pair : stream.path("values")) {
                    if (!pair.isArray() || pair.size() < 2) {
                        continue;
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("source", app);
                    item.put("timestamp", pair.get(0).asString(""));
                    item.put("line", abbreviate(pair.get(1).asString("")));
                    out.add(item);
                    if (out.size() >= 15) {
                        return out;
                    }
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[ObservabilitySources] 读取 Loki 错误日志失败：{}", e.toString());
            return List.of();
        }
    }

    private List<Map<String, Object>> fetchTempoTraces() {
        try {
            long end = Instant.now().getEpochSecond();
            long start = end - 900;
            String body = restClient.get()
                    .uri(tempoUrl + "/api/search?limit=10&start=" + start + "&end=" + end)
                    .retrieve().body(String.class);
            if (body == null || body.isBlank()) {
                return List.of();
            }
            JsonNode traces = objectMapper.readTree(body).path("traces");
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode trace : traces) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("traceId", trace.path("traceID").asString(""));
                item.put("service", trace.path("rootServiceName").asString(""));
                item.put("name", trace.path("rootTraceName").asString(""));
                item.put("startTimeUnixNano", trace.path("startTimeUnixNano").asString(""));
                item.put("durationMs", trace.path("durationMs").asLong(0));
                out.add(item);
                if (out.size() >= 10) {
                    break;
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[ObservabilitySources] 读取 Tempo 链路失败：{}", e.toString());
            return List.of();
        }
    }

    private List<Map<String, Object>> fetchChanges() {
        try {
            String body = restClient.get().uri(changesUrl).retrieve().body(String.class);
            if (body == null || body.isBlank()) {
                return List.of();
            }
            JsonNode root = objectMapper.readTree(body);
            JsonNode rows = root.isArray() ? root : root.path("changes");
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode row : rows) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("service", row.path("service").asString(""));
                item.put("version", row.path("version").asString(""));
                item.put("deployedAt", row.path("deployedAt").asString(""));
                item.put("operator", row.path("operator").asString(""));
                item.put("summary", abbreviate(row.path("summary").asString("")));
                out.add(item);
                if (out.size() >= 10) {
                    break;
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[ObservabilitySources] 读取发布变更清单失败：{}", e.toString());
            return List.of();
        }
    }

    private static String trimSlash(String url) {
        if (url == null) {
            return "";
        }
        String clean = url.trim();
        while (clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        return clean;
    }

    private static String abbreviate(String message) {
        if (message == null) {
            return "unavailable";
        }
        return message.length() > 200 ? message.substring(0, 200) : message;
    }
}