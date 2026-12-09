package com.aiops.aiopscopilot.controller;

import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 健康检查对外错误摘要的安全契约：隐藏 URL / 主机名，避免 /api/health/check
 * 在令牌泄露后顺带泄露内网拓扑。
 */
class HealthCheckControllerTest {

    private final HealthCheckController controller =
            new HealthCheckController("http://127.0.0.1:11434", "127.0.0.1",
                    "http://127.0.0.1:9090", "qwen3:8b", "deepseek-r1:8b", "bge-m3");

    private String summary(Exception e) throws Exception {
        Method method = HealthCheckController.class.getDeclaredMethod("errorSummary", Exception.class);
        method.setAccessible(true);
        return (String) method.invoke(null, e);
    }

    @Test
    void urlAndHostAreHidden() throws Exception {
        Exception e = new RuntimeException("connection refused: http://10.0.0.8:9090/-/healthy");

        String summary = summary(e);

        assertFalse(summary.contains("10.0.0.8"), summary);
        assertFalse(summary.contains("9090"), summary);
        assertTrue(summary.contains("[URL 已隐藏]"), summary);
    }

    @Test
    void rootCauseMessageIsPreferred() throws Exception {
        Exception e = new RuntimeException("wrapper",
                new IllegalStateException("connect to http://internal-host:8080 failed"));

        assertEquals("connect to [URL 已隐藏] failed", summary(e));
    }

    @Test
    void nullMessageFallsBackToTypeAndTruncatesLongText() throws Exception {
        assertEquals("RuntimeException", summary(new RuntimeException()));

        String longText = "x".repeat(260);
        String summary = summary(new RuntimeException(longText));
        assertEquals(201, summary.length(), "超过 200 字应截断并追加省略号");
    }
}
