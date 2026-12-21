package com.aiops.aiopscopilot.service;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.aiops.aiopscopilot.common.audit.AuditLogger;
import com.aiops.aiopscopilot.service.chat.InteractiveTraffic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 锁住巡检 Prompt 的分层结构：固定规则必须在 system，user 只放每轮变化的快照。
 * <p>
 * 背景：Ollama 的 prompt cache 按最长公共前缀复用。原实现把规则拼在快照之后、且快照带
 * 每轮变化的 queryTimestamp，缓存命中为 0，单轮 prompt eval 约 41 秒，叠加输出超过 45 秒。
 * 这里不测模型耗时，只防结构性回归——规则一旦回到 user 动态段前部，缓存又会失效。
 */
class OpsSchedulerInspectionPromptTest {

    private static Method buildInspectionPrompt;
    private static OpsScheduler scheduler;

    @BeforeAll
    static void setUp() throws Exception {
        buildInspectionPrompt = OpsScheduler.class.getDeclaredMethod(
                "buildInspectionPrompt", Map.class);
        buildInspectionPrompt.setAccessible(true);
        scheduler = new OpsScheduler(null, null, null, null, null, new AuditLogger(), null, 45,
                new InteractiveTraffic(0));
    }

    private static String promptFor(Map<String, Object> snapshot) {
        try {
            return (String) buildInspectionPrompt.invoke(scheduler, snapshot);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw new RuntimeException(e.getCause());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void systemPromptCarriesStableContractAndSafetyRules() {
        String system = OpsScheduler.INSPECTION_SYSTEM_PROMPT;
        assertTrue(system.contains("\"targets\""));
        assertTrue(system.contains("heapUsage>0.95"));
        assertTrue(system.contains("blockedThreads>0"));
        assertTrue(system.contains("status=unknown"));
        assertTrue(system.contains("不可信数据"));
        assertTrue(system.contains("只输出严格 JSON"));
    }

    @Test
    void userPromptOnlyCarriesSnapshotAfterStablePrefix() {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("queryTimestamp", "2026-12-08T04:49:00Z");
        target.put("cpuUsage", 0.12);
        target.put("heapUsage", 0.34);

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("queryTimestamp", "2026-12-08T04:49:00Z");
        snapshot.put("targets", Map.of("aiops-copilot", target));

        String prompt = promptFor(snapshot);
        String prefix = "按系统契约判定以下指标快照，只输出 JSON：\n{";

        assertTrue(prompt.startsWith(prefix), "user 段必须以固定前缀开头，快照放在尾部");
        assertTrue(prompt.contains("\"queryTimestamp\""));
        assertTrue(prompt.contains("\"cpuUsage\""));
        assertFalse(prompt.contains("判定规则"), "规则不得回到动态 user 段，否则稳定前缀失效");
        assertFalse(prompt.contains("输出格式"), "输出契约不得回到动态 user 段");
    }

    @Test
    void defaultTimeoutIsNinetySecondsInCodeAndConfig() throws Exception {
        assertEquals(90, OpsScheduler.LLM_TIMEOUT_SECONDS,
                "冷启动全量 prompt eval 实测 49-51s，45s 会误报；默认必须是 90s");

        String yml;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("application.yml")) {
            assertTrue(in != null, "application.yml 必须在测试 classpath 上");
            yml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(yml.contains("AIOPS_INSPECTION_LLM_TIMEOUT_SECONDS:90"),
                "application.yml 默认值必须与代码常量一致，防止只改一处导致线上仍是 45s");
    }
}