package com.aiops.aiopscopilot.service.chat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import com.aiops.aiopscopilot.common.exception.BusinessException;

import reactor.core.publisher.Sinks;

/**
 * 一次会话（可变，所有读写都在实例监视器内完成）。
 * <p>
 * 四种模式（{@link Mode}）：自由对话 / 知识库问答 / 运维问答 / 智能客服。模式创建后不可切换——
 * 它们共用同一套消息列表，但提示词、渠道与前端渲染完全不同。
 * <p>
 * 并发约束：同一会话同一时刻只允许一路生成（{@link #beginTurn} / {@link #beginGeneration}），
 * 否则两条回复会交错写进同一个占位消息。全局不设锁：单 Ollama 本来就串行，
 * 多个会话并发的代价只是排队，由前端的让路/巡检状态提示如实告知（SSE meta 事件）。
 */
@NullMarked
public final class Conversation {

    public enum Mode {
        CHAT, RAG, OPS, CS;

        public String json() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static @Nullable Mode fromJson(@Nullable String raw) {
            if (raw == null) {
                return null;
            }
            for (Mode mode : values()) {
                if (mode.json().equals(raw)) {
                    return mode;
                }
            }
            return null;
        }
    }

    /** 单会话消息条数上限：只影响"翻到最前面还能看到多早"，不影响提示词窗口（后者由预算决定） */
    static final int MAX_MESSAGES = 200;

    private final String id;
    private final Mode mode;
    private final Instant createdAt;
    private final List<ChatMessage> messages = new ArrayList<>();

    private String title = "";
    private boolean deep;
    private Instant updatedAt;
    private boolean generating;
    private Sinks.@Nullable One<String> stopSignal;
    /** 软删除时间戳（epoch 毫秒）；-1 表示未删除 */
    private long deletedAtMs = -1L;

    Conversation(String id, Mode mode, boolean deep, Instant now) {
        this.id = id;
        this.mode = mode;
        this.deep = deep;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public synchronized String id() {
        return id;
    }

    public synchronized Mode mode() {
        return mode;
    }

    public synchronized String title() {
        return title;
    }

    public synchronized boolean deep() {
        return deep;
    }

    /** 会话内切换快/深通道；必须在空闲时调用，避免中途换模型导致请求与超时口径不一致 */
    public synchronized void setDeep(boolean deep) {
        ensureIdle();
        this.deep = deep;
    }

    public synchronized Instant createdAt() {
        return createdAt;
    }

    public synchronized Instant updatedAt() {
        return updatedAt;
    }

    public synchronized boolean isGenerating() {
        return generating;
    }

    /** 消息快照（最新在末尾的副本，调用方可自由遍历） */
    public synchronized List<ChatMessage> messages() {
        return List.copyOf(messages);
    }

    public synchronized int size() {
        return messages.size();
    }

    public synchronized @Nullable ChatMessage lastMessage() {
        return messages.isEmpty() ? null : messages.getLast();
    }

    public synchronized @Nullable ChatMessage find(String messageId) {
        for (ChatMessage message : messages) {
            if (message.id().equals(messageId)) {
                return message;
            }
        }
        return null;
    }

    synchronized void touch(Instant now) {
        updatedAt = now;
    }

    /** 首条用户消息进来时取标题；已有标题则不动 */
    synchronized void autoTitle(String userText) {
        if (!title.isEmpty()) {
            return;
        }
        // Java 默认 \s 只匹配 ASCII 空白；中文输入法常见的全角空格 U+3000 与 NBSP 需显式包含
        String flat = userText.replaceAll("[\\s\\u3000\\u00A0]+", " ").strip();
        if (flat.isEmpty()) {
            return;
        }
        // 按 Unicode 码点截前 24 个字（不劈开代理对），超长加省略号
        int kept = Math.min(24, flat.codePointCount(0, flat.length()));
        int end = flat.offsetByCodePoints(0, kept);
        title = end < flat.length() ? flat.substring(0, end) + "…" : flat;
    }

    synchronized void append(ChatMessage message) {
        if (messages.size() >= MAX_MESSAGES) {
            messages.removeFirst();
        }
        messages.add(message);
    }

    synchronized void replace(ChatMessage message) {
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).id().equals(message.id())) {
                messages.set(i, message);
                return;
            }
        }
    }

    /** 去掉末尾连续的助手消息（重新生成 / 回退用），返回是否有改动 */
    synchronized boolean dropTrailingAssistant() {
        boolean changed = false;
        while (!messages.isEmpty() && !messages.getLast().isUser()) {
            messages.removeLast();
            changed = true;
        }
        return changed;
    }

    /** 从指定消息（含）起截断，返回是否找到了该消息 */
    synchronized boolean truncateFrom(String messageId) {
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).id().equals(messageId)) {
                messages.subList(i, messages.size()).clear();
                return true;
            }
        }
        return false;
    }

    /**
     * 原子地"追加用户消息 + 助手占位 + 抢占生成权"。
     * 必须一个监视器内完成：先 ensureIdle 再 append 的两段式写法，在并发点击下
     * 会让两条用户消息都进历史、只有一路真正生成。
     */
    synchronized boolean beginTurn(ChatMessage userMessage, ChatMessage assistantPlaceholder) {
        if (generating) {
            return false;
        }
        append(userMessage);
        append(assistantPlaceholder);
        generating = true;
        return true;
    }

    /** 重新生成的入口：历史末尾已是用户消息，只需追加新的助手占位并抢占生成权 */
    synchronized boolean beginGeneration(ChatMessage assistantPlaceholder) {
        if (generating) {
            return false;
        }
        append(assistantPlaceholder);
        generating = true;
        return true;
    }

    /** 最后一条用户消息（生成前用于组 prompt） */
    synchronized @Nullable ChatMessage lastUserMessage() {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i).isUser()) {
                return messages.get(i);
            }
        }
        return null;
    }

    /** 登记本路生成的"停止闸门"；返回 false 表示该路已不属于当前生成（防御，正常不会发生） */
    synchronized boolean registerStop(Sinks.One<String> signal) {
        if (!generating) {
            return false;
        }
        stopSignal = signal;
        return true;
    }

    /**
     * 请求停止当前生成（幂等）：闸门触发后上游被取消，流会以 finish=cancelled 正常收尾。
     * 返回 false 表示当前没有在途生成（停止按钮晚于自然结束点了一下，属正常）。
     */
    public synchronized boolean stopActive() {
        Sinks.One<String> signal = stopSignal;
        if (signal == null) {
            return false;
        }
        signal.tryEmitValue("stop");
        return true;
    }

    synchronized void endGeneration() {
        stopSignal = null;
        generating = false;
    }

    synchronized void delete(Instant now) {
        deletedAtMs = now.toEpochMilli();
        updatedAt = now;
    }

    synchronized void restore() {
        deletedAtMs = -1L;
    }

    public synchronized boolean isDeleted() {
        return deletedAtMs >= 0;
    }

    synchronized long deletedAtMs() {
        return deletedAtMs;
    }

    /** 不在生成中却残留 streaming 占位（异常收尾 / 状态漂移）：收敛为可重试的错误消息 */
    synchronized void settleStaleStreaming() {
        if (generating) {
            return;
        }
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage message = messages.get(i);
            if (message.isStreaming()) {
                messages.set(i, message.withFinish(ChatMessage.ERROR, message.content(), message.reasoning(),
                        "生成中断，连接已失效，请重新生成", null, null));
            }
        }
    }

    /** 生成期间禁止改历史（回退 / 重新生成 / 删除），否则提示词与界面会对不上 */
    void ensureIdle() {
        if (isGenerating()) {
            throw new BusinessException(409, "该对话正在生成中，请等当前回复完成或先停止");
        }
    }
}
