package com.aiops.aiopscopilot.service.chat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.aiops.aiopscopilot.common.exception.BusinessException;
import com.aiops.aiopscopilot.service.chat.Conversation.Mode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话状态机：消息追加/抢占/回退/截断/标题/残留占位收敛。
 * <p>
 * 这些方法都在实例监视器内执行，是并发点击下的最后一道防线（例如连点两次发送，
 * 只能有一条用户消息进历史），因此逐条覆盖。
 */
class ConversationTest {

    /** 固定时钟，避免用例对真实时间敏感 */
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-30T08:00:00Z"), ZoneOffset.UTC);

    private final ConversationStore store = new ConversationStore(CLOCK);

    private Conversation chat() {
        return store.create(Mode.CHAT, false);
    }

    @Test
    void autoTitleUsesFirstUserMessageAndKeepsExistingTitle() {
        Conversation conversation = chat();
        assertEquals("", conversation.title(), "新会话未命名");

        conversation.autoTitle("  帮我  看看数据库连接池  ");
        assertEquals("帮我 看看数据库连接池", conversation.title(), "空白应折叠为单个空格");

        conversation.autoTitle("第二条消息不覆盖标题");
        assertEquals("帮我 看看数据库连接池", conversation.title());
    }

    @Test
    void autoTitleTruncatesByCodePointWithoutBreakingSurrogates() {
        Conversation conversation = chat();
        conversation.autoTitle("😀".repeat(30));

        String title = conversation.title();
        assertEquals(25, title.codePointCount(0, title.length()), "24 个字 + 省略号");
        assertTrue(title.endsWith("…"));
    }

    @Test
    void beginTurnIsAtomicAndRejectsSecondConcurrentTurn() {
        Conversation conversation = chat();
        ChatMessage first = ChatMessage.user("u1", "第一条", CLOCK.instant());
        ChatMessage placeholder = ChatMessage.streaming("a1", CLOCK.instant());

        assertTrue(conversation.beginTurn(first, placeholder));
        assertTrue(conversation.isGenerating());
        assertEquals(2, conversation.size());

        assertFalse(conversation.beginTurn(ChatMessage.user("u2", "第二条", CLOCK.instant()),
                ChatMessage.streaming("a2", CLOCK.instant())));
        assertEquals(2, conversation.size(), "被拒绝的发送不得写入任何消息");
    }

    @Test
    void beginGenerationOnlyAppendsPlaceholder() {
        Conversation conversation = chat();
        conversation.append(ChatMessage.user("u1", "问题", CLOCK.instant()));

        assertTrue(conversation.beginGeneration(ChatMessage.streaming("a1", CLOCK.instant())));
        assertEquals(2, conversation.size());
        assertFalse(conversation.beginGeneration(ChatMessage.streaming("a2", CLOCK.instant())));

        conversation.endGeneration();
        assertFalse(conversation.isGenerating());
        assertFalse(conversation.stopActive(), "收尾后闸门已清空");
    }

    @Test
    void lastUserMessageSkipsTrailingAssistantPlaceholder() {
        Conversation conversation = chat();
        conversation.append(ChatMessage.user("u1", "第一问", CLOCK.instant()));
        conversation.append(ChatMessage.reply("a1", "第一答", CLOCK.instant()));
        conversation.append(ChatMessage.user("u2", "第二问", CLOCK.instant()));
        conversation.append(ChatMessage.streaming("a2", CLOCK.instant()));

        ChatMessage lastUser = conversation.lastUserMessage();
        assertNotNull(lastUser);
        assertEquals("u2", lastUser.id());
    }

    @Test
    void dropTrailingAssistantAndTruncateFrom() {
        Conversation conversation = chat();
        conversation.append(ChatMessage.user("u1", "第一问", CLOCK.instant()));
        conversation.append(ChatMessage.reply("a1", "第一答", CLOCK.instant()));
        conversation.append(ChatMessage.user("u2", "第二问", CLOCK.instant()));
        conversation.append(ChatMessage.reply("a2", "第二答", CLOCK.instant()));

        assertTrue(conversation.dropTrailingAssistant());
        assertEquals(3, conversation.size());
        assertFalse(conversation.dropTrailingAssistant(), "末尾已是用户消息时无可丢弃");

        assertTrue(conversation.truncateFrom("u1"));
        assertEquals(0, conversation.size());
        assertFalse(conversation.truncateFrom("不存在"));
    }

    @Test
    void stopActiveRequiresRegisteredSignalAndEndGenerationClearsIt() {
        Conversation conversation = chat();
        conversation.beginTurn(ChatMessage.user("u1", "问题", CLOCK.instant()),
                ChatMessage.streaming("a1", CLOCK.instant()));

        assertFalse(conversation.stopActive(), "尚未登记闸门时停止不生效（正常路径不会遇到）");

        reactor.core.publisher.Sinks.One<String> signal = reactor.core.publisher.Sinks.one();
        assertTrue(conversation.registerStop(signal));
        assertTrue(conversation.stopActive());

        conversation.endGeneration();
        assertFalse(conversation.stopActive());
    }

    @Test
    void settleStaleStreamingOnlyConvergesWhenNotGenerating() {
        Conversation conversation = chat();
        conversation.append(ChatMessage.streaming("a1", CLOCK.instant()));

        // 不在生成中：残留占位应收敛为可重试的错误消息
        conversation.settleStaleStreaming();
        ChatMessage settled = conversation.find("a1");
        assertNotNull(settled);
        assertEquals(ChatMessage.ERROR, settled.finish());
        assertNotNull(settled.error());
        assertTrue(settled.error().contains("生成中断"));

        // 正在生成：不得误伤实时写回的占位
        Conversation generating = chat();
        generating.beginTurn(ChatMessage.user("u2", "问", CLOCK.instant()),
                ChatMessage.streaming("a2", CLOCK.instant()));
        generating.settleStaleStreaming();
        ChatMessage live = generating.find("a2");
        assertNotNull(live);
        assertTrue(live.isStreaming());
    }

    @Test
    void requireSettlesStalePlaceholderOnRead() {
        Conversation conversation = chat();
        conversation.append(ChatMessage.streaming("a1", CLOCK.instant()));

        Conversation loaded = store.require(conversation.id());

        ChatMessage settled = loaded.find("a1");
        assertNotNull(settled);
        assertEquals(ChatMessage.ERROR, settled.finish(), "读取路径也要收敛残留占位");
    }

    @Test
    void touchMovesConversationToTopOfList() {
        MutableClock clock = new MutableClock();
        ConversationStore touchStore = new ConversationStore(clock);
        Conversation first = touchStore.create(Mode.CHAT, false);
        clock.advance(Duration.ofMinutes(2));
        Conversation second = touchStore.create(Mode.CHAT, false);
        assertEquals(second.id(), touchStore.list().get(0).id(), "最新创建的会话默认在最前");

        clock.advance(Duration.ofMinutes(1));
        touchStore.touch(first.id());

        assertEquals(first.id(), touchStore.list().get(0).id(), "打开旧会话后应回到最前");
        assertTrue(first.updatedAt().isAfter(second.updatedAt()));
    }

    @Test
    void deleteHidesConversationUntilRestored() {
        Conversation conversation = chat();
        store.delete(conversation.id());

        assertTrue(conversation.isDeleted());
        assertEquals(404, assertThrows(BusinessException.class,
                () -> store.require(conversation.id())).getCode());
        assertTrue(store.list().stream().noneMatch(c -> c.id().equals(conversation.id())));

        store.restore(conversation.id());
        assertFalse(conversation.isDeleted());
        assertEquals(conversation.id(), store.require(conversation.id()).id());
    }

    @Test
    void repeatedDeleteKeepsOriginalUndoDeadline() {
        MutableClock clock = new MutableClock();
        ConversationStore store = new ConversationStore(clock);
        Conversation conversation = store.create(Mode.CHAT, false);

        store.delete(conversation.id());
        long firstDeletedAt = conversation.deletedAtMs();
        clock.advance(Duration.ofMinutes(9));
        store.delete(conversation.id());

        assertEquals(firstDeletedAt, conversation.deletedAtMs(), "重复删除不得重置 10 分钟撤销计时");
    }

    @Test
    void deleteOrTruncateWhileGeneratingIsRejected() {
        Conversation conversation = chat();
        conversation.beginTurn(ChatMessage.user("u1", "问题", CLOCK.instant()),
                ChatMessage.streaming("a1", CLOCK.instant()));

        assertEquals(409, assertThrows(BusinessException.class,
                () -> store.delete(conversation.id())).getCode());
        assertEquals(409, assertThrows(BusinessException.class, conversation::ensureIdle).getCode());
    }

    @Test
    void modeFromJsonRoundTrip() {
        assertEquals(Mode.CHAT, Mode.fromJson("chat"));
        assertEquals(Mode.RAG, Mode.fromJson("rag"));
        assertEquals(Mode.CS, Mode.fromJson("cs"));
        assertNull(Mode.fromJson("rp"), "旧版角色扮演模式已移除");
        assertNull(Mode.fromJson("unknown"));
        assertNull(Mode.fromJson(null));
    }

    /** 可前进的时钟：验证软删除撤销窗口在重复删除后不被延长 */
    private static final class MutableClock extends Clock {
        private Instant now = CLOCK.instant();

        void advance(Duration delta) {
            now = now.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void fixedClockIsUsedForTimestamps() {
        Instant before = Instant.parse("2026-11-30T08:00:00Z");
        Conversation conversation = store.create(Mode.RAG, true);

        assertEquals(before, conversation.createdAt().atZone(ZoneId.of("UTC")).toInstant());
        assertTrue(conversation.deep());
    }
}
