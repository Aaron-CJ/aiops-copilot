package com.aiops.aiopscopilot.service.chat;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import com.aiops.aiopscopilot.service.chat.Conversation.Mode;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * {@link ChatStreamer} 的 Spring AI 实现。
 * <p>
 * 快速/深度两条通道都通过 {@link DeepChatGateway}：生产可配远程 OpenAI 兼容模型，
 * 本地 Ollama 只作为可关闭的最后兜底。这样聊天主路径不再被单机 Ollama 的串行能力绑死。
 * OPS 模式走带 Prometheus / 健康工具的 {@code opsChatGateway}：远程 Function Calling 优先，
 * 远程全失败再回落本地 opsAgentClient（两者共用同一套工具与系统提示词）。
 * 不在本类设置任何超时：流式链路的超时由 {@link ChatService} 的 takeUntil/timeout 统一控制，
 * 避免框架级读超时把长思考的合法停顿误杀。
 */
@Component
@NullMarked
public class SpringAiChatStreamer implements ChatStreamer {

    private final DeepChatGateway fastGateway;
    private final DeepChatGateway deepGateway;
    private final DeepChatGateway opsGateway;

    public SpringAiChatStreamer(@Qualifier("fastChatGateway") DeepChatGateway fastGateway,
                                @Qualifier("deepChatGateway") DeepChatGateway deepGateway,
                                @Qualifier("opsChatGateway") DeepChatGateway opsGateway) {
        this.fastGateway = fastGateway;
        this.deepGateway = deepGateway;
        this.opsGateway = opsGateway;
    }

    @Override
    public Flux<Chunk> stream(Request request) {
        List<Message> messages = new ArrayList<>(request.history().size());
        for (Turn turn : request.history()) {
            messages.add("assistant".equals(turn.role())
                    ? new AssistantMessage(turn.content())
                    : new UserMessage(turn.content()));
        }
        if (request.mode() == Mode.OPS) {
            // 远程 ops 客户端与本地 opsAgentClient 的 defaultSystem 均包含 AIOps 人设与指标白名单，这里不再覆盖。
            // 工具调用在同步 call 内完成；外层仍用 Flux 承接 ChatService 的停止/超时/落库流程，
            // 并利用网关做到：远程主 → 远程备 → 本地工具调用兜底，且记录实际命中后端模型。
            return opsGateway.stream(backend -> Mono.fromCallable(() -> {
                String reply = backend.client().prompt()
                        .messages(messages)
                        .user(request.user())
                        .call()
                        .content();
                return new Chunk(reply == null ? "" : reply, null, null, null, "stop", backend.model());
            }).subscribeOn(Schedulers.boundedElastic()).flux());
        }
        DeepChatGateway gateway = request.deep() ? deepGateway : fastGateway;
        return gateway.stream(backend -> {
            ChatClient.ChatClientRequestSpec spec = backend.client().prompt()
                    .system(request.system())
                    .messages(messages)
                    .user(request.user())
                    .options(backend.thinkingOptions());
            return spec.stream().chatResponse()
                    .concatMapIterable(response -> toChunks(response, backend.model()));
        });
    }

    /** 一次 ChatResponse 拆分出正文/思考/用量/结束原因/实际后端模型五个增量字段（字段可能为空） */
    private static List<Chunk> toChunks(ChatResponse response, String model) {
        if (response == null) {
            return List.of();
        }
        var result = response.getResult();
        if (result == null) {
            return List.of();
        }
        String text = null;
        String reasoning = null;
        var output = result.getOutput();
        if (output != null) {
            String raw = output.getText();
            if (raw != null && !raw.isEmpty()) {
                text = raw;
            }
            Object thinking = output.getMetadata().get("thinking");
            if (thinking != null) {
                String rawThinking = String.valueOf(thinking);
                if (!rawThinking.isEmpty()) {
                    reasoning = rawThinking;
                }
            }
        }
        Integer promptTokens = null;
        Integer outputTokens = null;
        if (response.getMetadata() != null) {
            Usage usage = response.getMetadata().getUsage();
            if (usage != null) {
                promptTokens = usage.getPromptTokens();
                outputTokens = usage.getCompletionTokens();
            }
        }
        String finishReason = result.getMetadata() == null
                ? null
                : nonBlank(result.getMetadata().getFinishReason());
        if (text == null && reasoning == null && promptTokens == null && outputTokens == null && finishReason == null) {
            return List.of();
        }
        return List.of(new Chunk(text, reasoning, promptTokens, outputTokens, finishReason, model));
    }

    private static @Nullable String nonBlank(@Nullable String value) {
        return value == null || value.isBlank() ? null : value;
    }
}