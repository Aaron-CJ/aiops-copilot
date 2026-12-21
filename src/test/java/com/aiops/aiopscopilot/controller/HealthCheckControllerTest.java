package com.aiops.aiopscopilot.controller;

import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import com.sun.net.httpserver.HttpServer;

import com.aiops.aiopscopilot.service.MetricsService;
import com.aiops.aiopscopilot.service.chat.DeepChatGateway;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 健康检查的关键分支（不起 Spring 容器，用 JDK 内置 HttpServer 模拟依赖）：
 * <ul>
 *   <li>模型全在位（含 vendor 回报的 :latest 后缀变体）→ ollama UP</li>
 *   <li>进程活着但模型缺失 → WARN 并列出缺失清单（否则巡检会静默全走降级）</li>
 *   <li>/api/tags 返回非法 JSON → 按"全不在位"处理为 WARN，而不是 500</li>
 *   <li>依赖不可达（连接拒绝）→ DOWN 而非抛异常拖垮整个 /check</li>
 * </ul>
 */
class HealthCheckControllerTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** 在随机端口起一个模拟依赖服务器，返回 baseUrl */
    private String startServer(Map<String, String> routes) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        routes.forEach((path, body) -> server.createContext(path, exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }));
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 预占一个端口后立即关闭（不启动服务器），保证对该端口的连接被拒绝 */
    private String unreachableBaseUrl() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return "http://127.0.0.1:" + socket.getLocalPort();
        }
    }

    private HealthCheckController controller(String ollama, String milvusHost, String prometheus) {
        return new HealthCheckController(ollama, milvusHost, prometheus,
                "qwen3:8b", "deepseek-r1:8b", "bge-m3",
                new MetricsService(new SimpleMeterRegistry()));
    }

    @Test
    void remoteGatewaySkipsLocalOllamaAndReportsUp() throws IOException {
        String dead = unreachableBaseUrl();
        DeepChatGateway remote = new DeepChatGateway(null, List.of(
                new DeepChatGateway.Backend("zhipu", "glm-4.7-flash", null, null)));
        HealthCheckController remoteController = new HealthCheckController(
                dead, "127.0.0.1", dead, "qwen3:8b", "deepseek-r1:8b", "bge-m3",
                new MetricsService(new SimpleMeterRegistry()), remote, false);

        Map<String, Object> result = remoteController.check().getData();

        Map<?, ?> llm = (Map<?, ?>) result.get("ollama");
        assertEquals("UP", llm.get("status"), "配置了远程模型时不应因本机没有 Ollama 而把 LLM 判为 DOWN");
        assertEquals("remote", llm.get("mode"));
        assertEquals("zhipu", llm.get("provider"));
    }

    @Test
    void allModelsPresentIncludingLatestSuffixYieldsUp() throws IOException {
        String base = startServer(Map.of(
                "/api/tags", """
                        {"models":[{"name":"qwen3:8b:latest"},{"name":"deepseek-r1:8b"},{"name":"bge-m3:latest"}]}
                        """,
                "/-/healthy", "OK"));

        Map<String, Object> result = controller(base, "127.0.0.1", base).check().getData();

        assertEquals("UP", ((Map<?, ?>) result.get("ollama")).get("status"));
        assertEquals("UP", ((Map<?, ?>) result.get("prometheus")).get("status"));
        // Milvus 健康端口固定 9091（与 gRPC 19530 分离），单测环境不可控，只断言条目存在
        assertNotNull(result.get("milvus"));
        assertNotNull(result.get("jvmMemory"), "JVM 内存自检必须始终在报告里");
        assertNotNull(result.get("diskSpace"), "磁盘自检必须始终在报告里");
        assertEquals("UNKNOWN", ((Map<?, ?>) result.get("inspection")).get("status"),
                "尚未执行巡检时健康检查也要明确说出状态，而不是省略字段");
    }

    @Test
    void missingModelsYieldWarnWithList() throws IOException {
        String base = startServer(Map.of("/api/tags", "{\"models\":[{\"name\":\"qwen3:8b\"}]}"));

        Map<String, Object> result = controller(base, "127.0.0.1", base).check().getData();

        Map<?, ?> ollama = (Map<?, ?>) result.get("ollama");
        assertEquals("WARN", ollama.get("status"), "进程活着但模型缺失必须暴露为 WARN");
        assertEquals(java.util.List.of("deepseek-r1:8b", "bge-m3"), ollama.get("missingModels"));
    }

    @Test
    void invalidTagsBodyIsTreatedAsAllModelsMissing() throws IOException {
        String base = startServer(Map.of("/api/tags", "<html>gateway error</html>"));

        Map<String, Object> result = controller(base, "127.0.0.1", base).check().getData();

        Map<?, ?> ollama = (Map<?, ?>) result.get("ollama");
        assertEquals("WARN", ollama.get("status"), "非法 JSON 不应 500，按全不在位处理");
        assertEquals(java.util.List.of("qwen3:8b", "deepseek-r1:8b", "bge-m3"), ollama.get("missingModels"));
    }

    @Test
    void unreachableDependencyYieldsDownInsteadOfException() throws IOException {
        String dead = unreachableBaseUrl();
        startServer(Map.of("/api/tags", "{\"models\":[]}"));

        Map<String, Object> result = controller(dead, "127.0.0.1", dead).check().getData();

        assertEquals("DOWN", ((Map<?, ?>) result.get("ollama")).get("status"),
                "依赖不可达必须降级为 DOWN，不能让整个 /check 抛异常");
        assertEquals("DOWN", ((Map<?, ?>) result.get("prometheus")).get("status"));
        assertNotNull(((Map<?, ?>) result.get("ollama")).get("error"), "DOWN 必须携带错误详情");
    }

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