package com.aiops.aiopscopilot.service.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.ollama.api.OllamaChatOptions;

import reactor.core.publisher.Flux;

/**
 * 深度通道的多后端网关：远程按顺序降级，最后回落本地（Ollama）。
 * <p>
 * 默认链路（配了智谱 Key 时）：{@code glm-4.7-flash → glm-4-flash-250414 → 本地}。
 * 降级动机：智谱免费池会返回 1305/429“访问量过大”，此时直接落本地意味着 RAG 问答
 * 从秒级掉到几分钟；先在平台内换一个免费模型，体验损失小得多。
 * <p>
 * 规则：
 * <ul>
 *   <li>非流式：逐个远程重放，全失败才用本地；</li>
 *   <li>流式：<b>只在还没输出任何元素时</b>降级——一旦吐字再换后端，一段回复会混用
 *       两个模型的语气与事实，宁可把错误抛给前端 {@code onErrorResume} 收敛成 [ERROR]；</li>
 *   <li>本地永远是最后一层兜底，未配远程时行为与改造前完全一致。</li>
 * </ul>
 */
public final class DeepChatGateway {

    private static final Logger log = LoggerFactory.getLogger(DeepChatGateway.class);

    /** 一个后端 = 客户端 + 该后端"开思考"的选项 Builder + 用于日志/指标的模型名。
     *  2.0 的 {@code ChatClientRequestSpec.options()} 接收的是 {@code ChatOptions.Builder}，不是已 build 的选项对象。 */
    public record Backend(String provider, String model, ChatClient client, ChatOptions.Builder<?> thinkingOptions) {
    }

    /** 非流式调用的结果：既带业务返回值，也带实际命中的后端，供消息/任务/指标记录真实模型。 */
    public record CallResult<T>(Backend backend, T value) {
    }

    /** 降级事件回调：channel 由 AiConfig 传入（fast/deep/inspection），用于指标观测；测试可忽略。 */
    @FunctionalInterface
    public interface FallbackListener {
        void onFallback(String fromModel, String toModel, String reason);
    }

    private static final FallbackListener NOOP_LISTENER = (from, to, reason) -> { };

    private final Backend local;
    private final List<Backend> remotes;
    private final FallbackListener fallbackListener;

    public DeepChatGateway(Backend local, List<Backend> remotes) {
        this(local, remotes, NOOP_LISTENER);
    }

    public DeepChatGateway(Backend local, List<Backend> remotes, FallbackListener fallbackListener) {
        this.local = local;
        this.remotes = remotes == null ? List.of() : List.copyOf(remotes);
        this.fallbackListener = fallbackListener == null ? NOOP_LISTENER : fallbackListener;
    }

    /** 只有本地后端（未配置远程 Key 时的全部场景） */
    public static DeepChatGateway localOnly(ChatClient localClient, String localModel) {
        return new DeepChatGateway(new Backend("ollama", localModel, localClient,
                OllamaChatOptions.builder().enableThinking()), List.of());
    }

    /** 远程是否启用（供启动日志与健康检查展示） */
    public boolean remoteActive() {
        return !remotes.isEmpty();
    }

    /** 当前首选 provider；无远程时返回 ollama（本地兜底） */
    public String activeProvider() {
        return remotes.isEmpty() ? "ollama" : remotes.getFirst().provider();
    }

    /** 实际首选模型名：有远程时是第一档远程模型，否则是传入的本地模型名 */
    public String activeModelName(String localModelName) {
        return remotes.isEmpty() ? localModelName : remotes.getFirst().model();
    }

    /** 完整路由链（provider:model 顺序），供健康检查/排障展示真实降级顺序 */
    public List<String> chain() {
        List<String> chain = new ArrayList<>();
        for (Backend remote : remotes) {
            chain.add(remote.provider() + ":" + remote.model());
        }
        if (local != null) {
            chain.add(local.provider() + ":" + local.model());
        }
        return List.copyOf(chain);
    }

    /**
     * 非流式调用（RAG 问答、深度诊断、巡检）。按顺序尝试每个远程后端，全失败后用本地。
     */
    public <T> T call(Function<Backend, T> action) {
        return callWithBackend(action).value();
    }

    /** 同 {@link #call}，额外返回实际命中的后端（真实模型名）。 */
    public <T> CallResult<T> callWithBackend(Function<Backend, T> action) {
        RuntimeException last = null;
        for (int i = 0; i < remotes.size(); i++) {
            Backend remote = remotes.get(i);
            try {
                return new CallResult<>(remote, action.apply(remote));
            } catch (RuntimeException e) {
                last = e;
                log.warn("[DeepChatGateway] 远程模型 {} 调用失败，降级下一后端：{}", remote.model(), e.toString());
                notifyFallback(remote.model(), nextModelAfter(i), "remote_error");
            }
        }
        if (last != null) {
            log.warn("[DeepChatGateway] 远程后端全部失败，回落本地 {}：{}",
                    local != null ? local.model() : "?", last.toString());
        }
        Backend fallback = requireLocal();
        return new CallResult<>(fallback, action.apply(fallback));
    }

    /**
     * 只走远程、绝不回落本地：供无人值守的自动深度诊断使用。
     * <p>
     * 本地 deepseek-r1:8b 在纯 CPU 上单次数分钟，自动链路若回落会反复打满 CPU；
     * 远程全部失败时直接抛错，让任务如实 FAILED，而不是悄悄把负载转移到本机。
     */
    public <T> T callRemoteOnly(Function<Backend, T> action) {
        return callRemoteOnlyWithBackend(action).value();
    }

    /** 同 {@link #callRemoteOnly}，额外返回实际命中的远程后端。 */
    public <T> CallResult<T> callRemoteOnlyWithBackend(Function<Backend, T> action) {
        if (remotes.isEmpty()) {
            throw new IllegalStateException("未配置远程模型，自动深度诊断拒绝回落本地");
        }
        RuntimeException last = null;
        for (int i = 0; i < remotes.size(); i++) {
            Backend remote = remotes.get(i);
            try {
                return new CallResult<>(remote, action.apply(remote));
            } catch (RuntimeException e) {
                last = e;
                log.warn("[DeepChatGateway] 远程模型 {} 调用失败（不回落本地）：{}",
                        remote.model(), e.toString());
                if (i + 1 < remotes.size()) {
                    notifyFallback(remote.model(), remotes.get(i + 1).model(), "remote_error");
                }
            }
        }
        throw new IllegalStateException("远程模型全部失败，自动深度诊断不回落本地", last);
    }

    /**
     * 流式调用。某后端在<b>尚未输出任何元素</b>时报错则降级到下一后端；
     * 已输出过则重抛，避免一次回复混用两个模型。
     */
    public <T> Flux<T> stream(Function<Backend, Flux<T>> action) {
        return tryStream(0, action);
    }

    private <T> Flux<T> tryStream(int index, Function<Backend, Flux<T>> action) {
        if (index >= remotes.size()) {
            return action.apply(requireLocal());
        }
        Backend remote = remotes.get(index);
        Flux<T> flux;
        try {
            flux = action.apply(remote);
        } catch (RuntimeException e) {
            log.warn("[DeepChatGateway] 远程模型 {} 订阅即失败，降级下一后端：{}", remote.model(), e.toString());
            notifyFallback(remote.model(), nextModelAfter(index), "remote_error");
            return tryStream(index + 1, action);
        }
        AtomicBoolean emitted = new AtomicBoolean(false);
        return flux
                .doOnNext(ignored -> emitted.set(true))
                .onErrorResume(e -> {
                    if (emitted.get()) {
                        return Flux.error(e);
                    }
                    log.warn("[DeepChatGateway] 远程模型 {} 首包前失败，降级下一后端：{}",
                            remote.model(), e.toString());
                    notifyFallback(remote.model(), nextModelAfter(index), "remote_first_packet_error");
                    return tryStream(index + 1, action);
                });
    }

    private String nextModelAfter(int index) {
        if (index + 1 < remotes.size()) {
            return remotes.get(index + 1).model();
        }
        return local != null ? local.model() : null;
    }

    private void notifyFallback(String fromModel, String toModel, String reason) {
        if (toModel == null) {
            return;
        }
        try {
            fallbackListener.onFallback(fromModel, toModel, reason);
        } catch (RuntimeException e) {
            log.debug("[DeepChatGateway] fallback listener 异常（已忽略）：{}", e.toString());
        }
    }

    private Backend requireLocal() {
        if (local == null) {
            throw new IllegalStateException("深度通道未装配任何后端（本地 ChatClient 为空）");
        }
        return local;
    }
}
