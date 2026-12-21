package com.aiops.aiopscopilot.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 远程深度模型（智谱 BigModel）配置。
 * <p>
 * 智谱 {@code https://open.bigmodel.cn/api/paas/v4} 是 OpenAI 兼容协议，
 * 因此走 Spring AI 的 OpenAI 客户端而不是自研 SSE 解析。
 * <p>
 * {@code api-key} 刻意<b>不</b>写在 application.yml：它只出现在本机
 * {@code config/application-local.yml}（已被 .gitignore 排除），缺失时本类
 * {@link #enabled()} 为 false，全部 Bean 不装配——本地 Ollama 通道行为与改造前完全一致。
 */
@ConfigurationProperties(prefix = "aiops.models.zhipu")
public class ZhipuProperties {

    /** 智谱 API Key；为空表示未配置远程模型，一切走本地 Ollama */
    private String apiKey = "";

    /** OpenAI 兼容端点（注意是 /api/paas/v4，不是 OpenAI 的 /v1） */
    private String baseUrl = "https://open.bigmodel.cn/api/paas/v4";

    /** 远程对话模型；glm-4.7-flash 免费，支持思考开关与 Function Calling */
    private String model = "glm-4.7-flash";

    /**
     * 平台内降级模型：主模型返回 1305/429 时换它再试，仍失败才落本地。
     * 留空则不启用这一档。glm-4-flash-250414 同为永久免费、128K、工具调用正常，只是能力弱一档。
     */
    private String fallbackModel = "glm-4-flash-250414";

    /** 单次请求超时。深度诊断业务侧硬超时 15 分钟，远程模型响应远快于此 */
    private Duration timeout = Duration.ofMinutes(5);

    /**
     * 客户端级重试次数，默认 0：本项目自研了超时/降级/回落三层防线，
     * 客户端内部重试会绕开它们并放大延迟（与 spring.ai.retry.max-attempts=1 的取舍同理）。
     */
    private int maxRetries = 0;

    /** 配了 Key 才算启用远程通道 */
    public boolean enabled() {
        return apiKey != null && !apiKey.isBlank();
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getFallbackModel() {
        return fallbackModel;
    }

    public void setFallbackModel(String fallbackModel) {
        this.fallbackModel = fallbackModel;
    }

    public Duration getTimeout() {
        return timeout;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public void setMaxRetries(int maxRetries) {
        this.maxRetries = maxRetries;
    }
}
