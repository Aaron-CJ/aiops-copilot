package com.aiops.aiopscopilot.service.chat;

import java.time.Instant;
import java.util.List;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * 一条对话消息（不可变）。用户消息只有 role/content；助手消息额外带生成终态、思考过程、
 * 来源与 token 统计。JSON 序列化用小写字段名（record 组件名即属性名，不挂 Jackson 注解）。
 * <p>
 * {@code finish} 取值（前端据此决定气泡的收尾样式与可用操作）：
 * <ul>
 * <li>{@code streaming} — 生成中（占位，读到它的都是"刷新/跨设备查看"的旁路客户端）</li>
 * <li>{@code stop} — 模型自然收尾；{@code length} — 触达生成长度上限，内容可能被截断</li>
 * <li>{@code cancelled} — 用户点了停止或连接中断，正文是"已生成的部分"</li>
 * <li>{@code error} — 调用失败，{@code error} 带可读原因，正文可能保留失败前已生成的部分</li>
 * </ul>
 *
 * @param reasoning      深度通道（deepseek-r1）的思考过程，快通道为 null
 * @param sources        RAG 命中的知识来源名称（仅 RAG 助手消息）
 * @param retrievalMiss  RAG 未命中：正文是固定的"知识库中未找到相关信息"，未调用模型
 */
@NullMarked
public record ChatMessage(
        String id,
        String role,
        String content,
        String finish,
        @Nullable String reasoning,
        @Nullable String error,
        @Nullable List<String> sources,
        boolean retrievalMiss,
        @Nullable String model,
        @Nullable Stats stats,
        Instant createdAt) {

    public static final String USER = "user";
    public static final String ASSISTANT = "assistant";

    public static final String STREAMING = "streaming";
    public static final String STOP = "stop";
    public static final String LENGTH = "length";
    public static final String CANCELLED = "cancelled";
    public static final String ERROR = "error";

    /** token 与耗时统计：来自 Ollama 最终 chunk 的 usage（估算不到时为 0；当前前端暂未展示） */
    public record Stats(int promptTokens, int outputTokens, long firstTokenMs, long totalMs) {
    }

    public boolean isUser() {
        return USER.equals(role);
    }

    /** 能否作为历史送给模型：有正文，且不是生成中 / 失败的占位消息 */
    public boolean isUsableHistory() {
        return !STREAMING.equals(finish) && !ERROR.equals(finish) && !content.isBlank();
    }

    public boolean isStreaming() {
        return STREAMING.equals(finish);
    }

    static ChatMessage user(String id, String content, Instant at) {
        return new ChatMessage(id, USER, content, STOP, null, null, null, false, null, null, at);
    }

    static ChatMessage streaming(String id, Instant at) {
        return new ChatMessage(id, ASSISTANT, "", STREAMING, null, null, null, false, null, null, at);
    }

    /** 预写好的助手消息，不经过模型 */
    static ChatMessage reply(String id, String content, Instant at) {
        return new ChatMessage(id, ASSISTANT, content, STOP, null, null, null, false, null, null, at);
    }

    /** 生成中的快照写回（供刷新/跨设备的旁路客户端看到进行中的正文） */
    ChatMessage withProgress(String content, @Nullable String reasoning) {
        return new ChatMessage(id, ASSISTANT, content, STREAMING, reasoning, null, sources, false, model, null, createdAt);
    }

    ChatMessage withFinish(String finish, String content, @Nullable String reasoning, @Nullable String error,
                           @Nullable String model, @Nullable Stats stats) {
        return new ChatMessage(id, ASSISTANT, content, finish, reasoning, error, sources, retrievalMiss, model, stats, createdAt);
    }

    ChatMessage withSources(@Nullable List<String> sources) {
        return new ChatMessage(id, role, content, finish, reasoning, error, sources, retrievalMiss, model, stats, createdAt);
    }

    /** RAG 未命中的固定回复（不调用模型，也没有 token 统计） */
    static ChatMessage retrievalMiss(String id, String reply, Instant at) {
        return new ChatMessage(id, ASSISTANT, reply, STOP, null, null, List.of(), true, null, null, at);
    }
}
