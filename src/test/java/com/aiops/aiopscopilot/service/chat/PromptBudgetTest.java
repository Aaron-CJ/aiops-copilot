package com.aiops.aiopscopilot.service.chat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 提示词预算的纯单元测试。
 * <p>
 * 预算失效的后果是"静默截断"：Ollama 超出 num_ctx 后丢弃最前面的内容，系统提示词率先消失，
 * 表现为角色失忆、RAG 约束失效。因此这里重点覆盖"超预算时丢最旧、保最新"的裁剪顺序。
 */
class PromptBudgetTest {

    @Test
    void estimate_countsCjkAsOneTokenAndAsciiAsLess() {
        assertEquals(0, PromptBudget.estimate(null));
        assertEquals(0, PromptBudget.estimate(""));
        assertEquals(2, PromptBudget.estimate("你好"));
        assertEquals(1, PromptBudget.estimate("abc"));
        // 中文 2 + 英文 4 字符（≈2 token）
        assertEquals(4, PromptBudget.estimate("你好abcd"));
    }

    @Test
    void estimate_countsCjkPunctuationAndCurlyQuotesAsOneToken() {
        // 0x3002（。）与 0xFF0C（，）已被 c >= 0x2E80 覆盖；弯引号低于 0x2E80，靠单独条件覆盖
        assertEquals(3, PromptBudget.estimate("你好。"));
        assertEquals(3, PromptBudget.estimate("你好，"));
        assertEquals(1, PromptBudget.estimate("“"));
        assertEquals(1, PromptBudget.estimate("”"));
        assertEquals(2, PromptBudget.estimate("‘’"));
        // ASCII 句点仍按 0.28 计
        assertEquals(1, PromptBudget.estimate("..."));
    }

    @Test
    void fit_keepsEverythingWhenBudgetIsEnough() {
        List<ChatStreamer.Turn> history = List.of(
                new ChatStreamer.Turn("user", "第一问"),
                new ChatStreamer.Turn("assistant", "第一答"),
                new ChatStreamer.Turn("user", "第二问"));

        List<ChatStreamer.Turn> kept = PromptBudget.fit(history, 10, 10);

        assertEquals(history, kept, "预算充足时必须原样保留（含顺序）");
    }

    @Test
    void fit_dropsOldestTurnsFirst() {
        // 剩余预算 = 4096 - 500 - 80 - 3000 - 500 = 16；每条 "x"*10 约 3+6=9 token
        List<ChatStreamer.Turn> history = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            history.add(new ChatStreamer.Turn(i % 2 == 0 ? "user" : "assistant", "x".repeat(10)));
        }

        List<ChatStreamer.Turn> kept = PromptBudget.fit(history, 3000, 500);

        assertEquals(1, kept.size(), "只放得下最后一条：" + kept);
        assertEquals(history.getLast(), kept.getFirst());
    }

    @Test
    void fit_alwaysKeepsAtLeastLastTurnWhenBudgetIsNegative() {
        List<ChatStreamer.Turn> history = List.of(
                new ChatStreamer.Turn("user", "很早的问题"),
                new ChatStreamer.Turn("assistant", "很早的回答"));

        List<ChatStreamer.Turn> kept = PromptBudget.fit(history, PromptBudget.CONTEXT_TOKENS, 10);

        assertEquals(1, kept.size());
        assertEquals(history.getLast(), kept.getFirst());
        assertTrue(kept.getFirst().content().startsWith("很早的回答"));
    }

    @Test
    void fit_emptyHistoryReturnsEmpty() {
        assertTrue(PromptBudget.fit(List.of(), 100, 100).isEmpty());
    }
}
