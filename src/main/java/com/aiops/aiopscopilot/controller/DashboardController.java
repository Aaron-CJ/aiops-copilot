package com.aiops.aiopscopilot.controller;

import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.aiops.aiopscopilot.common.result.Result;
import com.aiops.aiopscopilot.service.ObservabilitySourcesService;
import com.aiops.aiopscopilot.service.OpsDashboardService;

/**
 * 数据实时看板接口：只读返回最近一轮巡检的指标快照、趋势历史与事件列表。
 * <p>
 * 全部数据来自内存遥测（{@link OpsDashboardService}），不会在轮询时重复查询
 * Prometheus / LLM，前端可高频刷新。
 */
@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {

    private final OpsDashboardService dashboardService;
    private volatile ObservabilitySourcesService observabilitySources;

    public DashboardController(OpsDashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @Autowired(required = false)
    void setObservabilitySources(ObservabilitySourcesService observabilitySources) {
        this.observabilitySources = observabilitySources;
    }

    @GetMapping("/overview")
    public Result<Map<String, Object>> overview() {
        return Result.success(dashboardService.overview());
    }

    /** 外部观测源摘要：Alertmanager 活跃告警与 Loki/Tempo 连通性（未配置时安全返回 DISABLED）。 */
    @GetMapping("/observability")
    public Result<Map<String, Object>> observability() {
        if (observabilitySources == null) {
            return Result.success(Map.of("sources", Map.of(), "activeAlerts", java.util.List.of()));
        }
        return Result.success(observabilitySources.summary());
    }
}