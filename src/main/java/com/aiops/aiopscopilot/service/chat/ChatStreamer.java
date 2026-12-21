package com.aiops.aiopscopilot.service.chat;

import java.util.List;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import com.aiops.aiopscopilot.service.chat.Conversation.Mode;

import reactor.core.publisher.Flux;

/**
 * 模型流式调用的最小接口：把 Spring AI 的 ChatClient 细节挡在 {@link ChatService} 之外，
 * 让"生成流程"（抢占、停止、超时、写回、收尾）可以脱离真实模型做单元测试。
 * <p>
 * 两个模型通道由实现方按 {@link Request#deep()} 选择：
 * fast = qwen3:8b（关闭思考链，交互默认）；deep = deepseek-r1:8b（开启思考链，慢但有推理过程）。
 * OPS 模式单独使用挂 Prometheus / 健康工具的 opsAgentClient。
 */
@NullMarked
public interface ChatStreamer {

    /**
     * @param mode    会话模式；OPS 走带工具的运维 Agent，其余按 deep 选快/深通道
     * @param system  系统提示词（RAG 约束 / 通用助手约束）
     * @param history 已经裁剪到预算内的历史（按时间正序）
     * @param user    本轮用户输入
     * @param deep    true 走深度推理通道
     */
    record Request(Mode mode, String system, List<Turn> history, String user, boolean deep) {
    }

    /** 历史中的一条消息；role 只有 user / assistant 两种取值 */
    record Turn(String role, String content) {
    }

    /**
     * 一个流式增量。text/reasoning/usage/finishReason/model 都可能为 null，但除 model 外至少一个非空——
     * 最终 chunk 可以只有 usage/finishReason；usage 只在模型最终 chunk 里出现；
     * finishReason 由上游给出（stop / length 等），可能为 null。
     * {@code model} 是实际产出该增量的后端模型名（经过网关降级后即真正命中的那一档）。
     */
    record Chunk(
            @Nullable String text,
            @Nullable String reasoning,
            @Nullable Integer promptTokens,
            @Nullable Integer outputTokens,
            @Nullable String finishReason,
            @Nullable String model) {

        /** 兼容不携带模型名的内部增量/测试桩；模型字段为 null 时由 ChatService 保持默认通道名。 */
        public Chunk(@Nullable String text, @Nullable String reasoning, @Nullable Integer promptTokens,
                     @Nullable Integer outputTokens, @Nullable String finishReason) {
            this(text, reasoning, promptTokens, outputTokens, finishReason, null);
        }
    }

    /** 按请求产出一串增量；取消订阅即停止读取（底层 HTTP 是否立刻断开由框架决定） */
    Flux<Chunk> stream(Request request);
}
