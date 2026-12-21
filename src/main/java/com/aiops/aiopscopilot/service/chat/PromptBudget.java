package com.aiops.aiopscopilot.service.chat;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * 提示词预算：保证 system + history + user + 输出预留不超过 Ollama 的 num_ctx。
 * <p>
 * 为什么需要显式预算：qwen3 / r1 在本机以 num_ctx=4096 运行。Ollama 的 /api/chat 在超窗时
 * 会先丢旧的非 system 消息并保留 system；但最后一条用户消息本身超限时，仍会进入 token 级
 * 截断，可能连系统提示一起丢（表现为助手失忆、RAG 约束失效）。客户端无法感知这种
 * 截断，所以必须在组 prompt 前自己裁历史，并给 RAG 上下文设硬上限。
 * <p>
 * 估算刻意保守（中文按 1 字 1 token、ASCII 按约 3.6 字符 1 token），宁可少带两轮历史，
 * 也不要让模型侧截断。真实 token 数由模型 tokenizer 决定，本类只做上界保护。
 */
@NullMarked
public final class PromptBudget {

    /** Qwen 系列默认上下文窗口 */
    public static final int CONTEXT_TOKENS = 4096;
    /** 给模型留的输出空间：不够会让回答在句中截断（finish=length） */
    public static final int OUTPUT_RESERVE_TOKENS = 500;
    /** 消息模板、工具描述等协议开销的安全余量 */
    public static final int SAFETY_MARGIN_TOKENS = 80;

    private PromptBudget() {
    }

    /**
     * 粗略 token 估算：CJK 与全角符号按 1，ASCII 按 0.28（约 3.6 字符/token）。
     * 入参允许为 null（调用方/单测用 0 表示"无文本"）。
     */
    public static int estimate(@Nullable String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double tokens = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            // 0x3002（。）与 0xFF0C（，）都已落在 c >= 0x2E80 内，不再重复列条件；
            // 0x2018/2019/201C/201D 是弯引号，小于 0x2E80，仍需单独按全角计
            tokens += (c >= 0x2E80 || c == 0x2018 || c == 0x2019 || c == 0x201C || c == 0x201D)
                    ? 1.0 : 0.28;
        }
        return (int) Math.ceil(tokens);
    }

    /**
     * 把历史裁到剩余预算内：从最新一条往前保留，放不下就丢弃更早的。
     * 至少保留最后一条消息（它通常是本轮用户输入的上文，丢掉会比超预算更糟）。
     *
     * @param history      完整历史（时间正序）
     * @param systemTokens 系统提示词估算 token
     * @param userTokens   本轮用户输入估算 token
     */
    public static List<ChatStreamer.Turn> fit(List<ChatStreamer.Turn> history, int systemTokens, int userTokens) {
        int budget = CONTEXT_TOKENS - OUTPUT_RESERVE_TOKENS - SAFETY_MARGIN_TOKENS - systemTokens - userTokens;
        if (history.isEmpty()) {
            return List.of();
        }
        if (budget <= 0) {
            return List.of(history.getLast());
        }
        List<ChatStreamer.Turn> kept = new ArrayList<>();
        int used = 0;
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatStreamer.Turn turn = history.get(i);
            int cost = estimate(turn.content()) + 6;
            if (used + cost > budget && !kept.isEmpty()) {
                break;
            }
            used += cost;
            kept.addFirst(turn);
        }
        return List.copyOf(kept);
    }
}
