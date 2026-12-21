package com.aiops.aiopscopilot.service.chat;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

import com.aiops.aiopscopilot.common.exception.BusinessException;
import com.aiops.aiopscopilot.service.KnowledgeRetriever;
import com.aiops.aiopscopilot.service.KnowledgeScopes;
import com.aiops.aiopscopilot.service.MetricsService;
import com.aiops.aiopscopilot.service.chat.Conversation.Mode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 对话编排的纯单元测试：用假 {@link ChatStreamer} 替代真实模型，验证"抢占 → 组 Prompt →
 * 写回 → 收尾"的完整链路，不依赖 Ollama / Milvus / Spring 容器。
 * <p>
 * 重点覆盖三类容易回归的问题：RAG 未命中必须短路且释放生成权；检索到的知识必须真的进入
 * 模型请求；停止/失败/重新生成都必须把会话从"生成中"收敛出来。
 */
class ChatServiceTest {

    private final ConversationStore store = new ConversationStore();
    private final RecordingStreamer streamer = new RecordingStreamer();
    private final KnowledgeRetriever retriever = mock(KnowledgeRetriever.class);
    private final MetricsService metrics = new MetricsService(new SimpleMeterRegistry());
    private final InteractiveTraffic traffic = new InteractiveTraffic(0L, System::currentTimeMillis);

    private final ChatService service = new ChatService(store, streamer, retriever, metrics, traffic,
            "qwen3:8b", "deepseek-r1:8b", 30, 60);

    // ------------------------------------------------------------------ 会话创建

    @Test
    void deepCanBeToggledInPlaceAndAppliesToNextTurn() {
        streamer.response = Flux.just(new ChatStreamer.Chunk("深度回答。", null, 8, 4, "stop"));
        Conversation conversation = service.create(Mode.CHAT, false);

        service.updateDeep(conversation.id(), true);
        assertTrue(conversation.deep());

        String placeholderId = service.send(conversation.id(), "需要严谨分析");
        awaitIdle(conversation);

        ChatStreamer.Request request = streamer.requests.getFirst();
        assertTrue(request.deep(), "会话内切到深度通道后，下一条请求必须使用 r1");
        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals("deepseek-r1:8b", reply.model());

        service.updateDeep(conversation.id(), false);
        assertFalse(conversation.deep(), "无需新建会话即可切回快通道");
    }

    @Test
    void deepToggleRejectsModesWithFixedChannel() {
        Conversation ops = service.create(Mode.OPS, false);
        Conversation cs = service.create(Mode.CS, false);

        assertEquals(400, assertThrows(BusinessException.class,
                () -> service.updateDeep(ops.id(), true)).getCode());
        assertEquals(400, assertThrows(BusinessException.class,
                () -> service.updateDeep(cs.id(), true)).getCode());
    }

    // ------------------------------------------------------------------ 发送与生成

    @Test
    void opsHistoryBudgetCountsDefaultSystemAndToolSchema() {
        streamer.response = Flux.just(new ChatStreamer.Chunk("长".repeat(1600), null, null, null, "stop"));
        Conversation conversation = service.create(Mode.OPS, false);
        for (int i = 0; i < 3; i++) {
            service.send(conversation.id(), "问题" + i);
            awaitIdle(conversation);
        }

        ChatStreamer.Request last = streamer.requests.getLast();
        assertEquals("", last.system(), "OPS 的系统提示词由 opsAgentClient 的 defaultSystem 承担");
        assertTrue(last.history().size() <= 2,
                "预算必须把 defaultSystem + 工具 schema 计入：0 预算时会保留两整轮（4 条），实际 "
                        + last.history().size() + " 条");
    }

    @Test
    void sendRejectsBlankMessage() {
        Conversation conversation = service.create(Mode.CHAT, false);

        assertEquals(400, assertThrows(BusinessException.class,
                () -> service.send(conversation.id(), null)).getCode());
        assertEquals(400, assertThrows(BusinessException.class,
                () -> service.send(conversation.id(), "   ")).getCode());
    }

    @Test
    void chatGenerationWritesFinalMessageWithUsageStats() {
        streamer.response = Flux.just(
                new ChatStreamer.Chunk("你好", null, null, null, null),
                new ChatStreamer.Chunk("。", null, 12, 3, "stop"));
        Conversation conversation = service.create(Mode.CHAT, false);

        String placeholderId = service.send(conversation.id(), "在吗");
        awaitIdle(conversation);

        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals(ChatMessage.STOP, reply.finish());
        assertEquals("你好。", reply.content());
        assertNotNull(reply.stats());
        assertEquals(12, reply.stats().promptTokens());
        assertEquals(3, reply.stats().outputTokens());
        assertEquals("qwen3:8b", reply.model());

        ChatStreamer.Request request = streamer.requests.getFirst();
        assertEquals("在吗", request.user());
        assertFalse(request.deep());
        assertTrue(request.history().isEmpty(), "首轮没有历史：" + request.history());
        assertTrue(request.system().contains("中文 AI 助手"));
    }

    @Test
    void replyModelUsesActualRemoteBackendReportedByStreamer() {
        streamer.response = Flux.just(
                new ChatStreamer.Chunk("远程回答。", null, 8, 4, "stop", "glm-4.7-flash"));
        Conversation conversation = service.create(Mode.CHAT, false);

        String placeholderId = service.send(conversation.id(), "在吗");
        awaitIdle(conversation);

        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals("glm-4.7-flash", reply.model(),
                "实际走了远程网关时，消息模型字段必须记录真实后端而不是本地 qwen3:8b");
    }

    @Test
    void replyModelTracksGatewayFallbackBackendReportedByStreamer() {
        streamer.response = Flux.just(
                new ChatStreamer.Chunk("降级远程回答。", null, 8, 4, "stop", "glm-4-flash-250414"));
        Conversation conversation = service.create(Mode.CHAT, true);

        String placeholderId = service.send(conversation.id(), "详细分析");
        awaitIdle(conversation);

        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals("glm-4-flash-250414", reply.model(),
                "主远程失败降级到备用远程后，模型字段必须记录实际命中的后端");
    }

    @Test
    void historyCarriesPreviousTurnsButNotCurrentUserMessage() {
        streamer.response = Flux.just(new ChatStreamer.Chunk("答一。", null, null, null, "stop"));
        Conversation conversation = service.create(Mode.CHAT, false);
        service.send(conversation.id(), "第一问");
        awaitIdle(conversation);

        streamer.response = Flux.just(new ChatStreamer.Chunk("答二。", null, null, null, "stop"));
        service.send(conversation.id(), "第二问");
        awaitIdle(conversation);

        ChatStreamer.Request second = streamer.requests.get(1);
        assertEquals("第二问", second.user());
        assertEquals(List.of(
                new ChatStreamer.Turn("user", "第一问"),
                new ChatStreamer.Turn("assistant", "答一。")), second.history());
    }

    @Test
    void ragHitInjectsRetrievedContextAndSources() {
        when(retriever.retrieve("差旅标准"))
                .thenReturn(new KnowledgeRetriever.Retrieval("【来源: 行政规定】\n住宿每晚 800 元",
                        List.of("行政规定")));
        streamer.response = Flux.just(new ChatStreamer.Chunk("住宿标准是 800 元。", null, 5, 6, "stop"));
        Conversation conversation = service.create(Mode.RAG, true);

        String placeholderId = service.send(conversation.id(), "差旅标准");
        awaitIdle(conversation);

        ChatStreamer.Request request = streamer.requests.getFirst();
        assertTrue(request.deep(), "显式 deep=true 时 RAG 走深度通道");
        assertTrue(request.user().contains("住宿每晚 800 元"), "检索上下文必须进入本轮用户消息");
        assertTrue(request.user().endsWith("差旅标准"));
        assertEquals(KnowledgeRetriever.RAG_SYSTEM_PROMPT, request.system());

        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals(List.of("行政规定"), reply.sources());
        assertEquals("deepseek-r1:8b", reply.model());
    }

    @Test
    void ragMissShortCircuitsModelAndReleasesGenerationLock() {
        when(retriever.retrieve("没有的问题")).thenReturn(null);
        Conversation conversation = service.create(Mode.RAG, true);

        String placeholderId = service.send(conversation.id(), "没有的问题");
        awaitIdle(conversation);

        assertTrue(streamer.requests.isEmpty(), "未命中不得调用模型");
        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals(ChatService.RAG_MISS_REPLY, reply.content());
        assertEquals(ChatMessage.STOP, reply.finish());
        assertTrue(reply.retrievalMiss());
        assertFalse(conversation.isGenerating(), "未命中也要释放生成权，否则会话永远卡在生成中");
    }

    @Test
    void customerServiceForcesFastChannelAndAnswersFromKnowledgeBase() {
        when(retriever.retrieve("页面怎么用", KnowledgeScopes.CUSTOMER_SERVICE))
                .thenReturn(new KnowledgeRetriever.Retrieval("【来源: 使用指南】\n点击左侧栏新建对话",
                        List.of("使用指南")));
        streamer.response = Flux.just(new ChatStreamer.Chunk("点击左侧栏的新建对话即可。", null, 5, 6, "stop"));
        Conversation conversation = service.create(Mode.CS, true);

        assertFalse(conversation.deep(), "智能客服固定快通道，显式 true 也不能切 r1");

        String placeholderId = service.send(conversation.id(), "页面怎么用");
        awaitIdle(conversation);

        ChatStreamer.Request request = streamer.requests.getFirst();
        assertFalse(request.deep());
        assertTrue(request.system().contains("智能客服"), request.system());
        assertTrue(request.user().contains("点击左侧栏新建对话"), "检索上下文必须进入本轮用户消息");
        assertTrue(request.user().endsWith("页面怎么用"));
        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals(List.of("使用指南"), reply.sources());
    }

    @Test
    void customerServiceMissReturnsFriendlyHandoffWithoutCallingModel() {
        when(retriever.retrieve("没有的问题", KnowledgeScopes.CUSTOMER_SERVICE)).thenReturn(null);
        Conversation conversation = service.create(Mode.CS, false);

        String placeholderId = service.send(conversation.id(), "没有的问题");
        awaitIdle(conversation);

        assertTrue(streamer.requests.isEmpty(), "未命中不得调用模型");
        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals(ChatService.CS_MISS_REPLY, reply.content());
        assertTrue(reply.retrievalMiss());
        assertFalse(conversation.isGenerating(), "未命中也要释放生成权");
    }

    @Test
    void customerServiceGreetingShortCircuitsKnowledgeRetrieval() {
        Conversation conversation = service.create(Mode.CS, false);

        String placeholderId = service.send(conversation.id(), "你好");
        awaitIdle(conversation);

        verify(retriever, never()).retrieve(anyString(), anyString());
        assertTrue(streamer.requests.isEmpty(), "寒暄不得调用模型");
        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertTrue(reply.content().contains("智能客服"), reply.content());
        assertTrue(reply.content().contains("页面操作"), "欢迎语应引导客服域能回答的页面操作/功能使用问题");
        assertFalse(reply.content().contains("报销"),
                "客服只检索 cs 域，欢迎语不得再引导公司制度/报销类内部问题");
        assertFalse(reply.retrievalMiss(), "寒暄是正常短回复，不是检索未命中");
    }

    @Test
    void retrievalFailureIsReportedAsReadableError() {
        when(retriever.retrieve("差旅标准")).thenThrow(new IllegalStateException("milvus down"));
        Conversation conversation = service.create(Mode.RAG, true);

        String placeholderId = service.send(conversation.id(), "差旅标准");
        awaitIdle(conversation);

        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals(ChatMessage.ERROR, reply.finish());
        assertTrue(reply.error().contains("知识库检索失败"), reply.error());
        assertTrue(reply.error().contains("Ollama"), "检索失败提示必须同时指出 Ollama 向量化链路：" + reply.error());
    }

    @Test
    void modelFailureIsReportedAsErrorAndUnlocksConversation() {
        streamer.response = Flux.error(new IllegalStateException("ollama down"));
        Conversation conversation = service.create(Mode.CHAT, false);

        String placeholderId = service.send(conversation.id(), "在吗");
        awaitIdle(conversation);

        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals(ChatMessage.ERROR, reply.finish());
        assertTrue(reply.error().startsWith("模型调用失败"), reply.error());
        assertTrue(reply.error().contains("ollama down"), reply.error());
        assertEquals("", reply.content());
    }

    @Test
    void stopKeepsPartialContentAndMarksCancelled() {
        streamer.response = Flux.concat(
                Flux.just(new ChatStreamer.Chunk("半句", null, null, null, null)),
                Flux.never());
        Conversation conversation = service.create(Mode.CHAT, false);

        String placeholderId = service.send(conversation.id(), "长问题");
        await(() -> !conversation.find(placeholderId).content().isEmpty());
        assertTrue(service.stop(conversation.id()), "在途生成应可被停止");
        awaitIdle(conversation);

        ChatMessage reply = conversation.find(placeholderId);
        assertNotNull(reply);
        assertEquals(ChatMessage.CANCELLED, reply.finish());
        assertEquals("半句", reply.content(), "已生成的部分必须保留");
    }

    @Test
    void secondSendWhileGeneratingIsRejected() {
        streamer.response = Flux.never();
        Conversation conversation = service.create(Mode.CHAT, false);

        service.send(conversation.id(), "第一问");

        assertEquals(409, assertThrows(BusinessException.class,
                () -> service.send(conversation.id(), "第二问")).getCode());

        stopAndAwait(conversation);
    }

    @Test
    void regenerateDropsLastAnswerAndRunsAgain() {
        streamer.response = Flux.just(new ChatStreamer.Chunk("答一。", null, null, null, "stop"));
        Conversation conversation = service.create(Mode.CHAT, false);
        service.send(conversation.id(), "第一问");
        awaitIdle(conversation);

        streamer.response = Flux.just(new ChatStreamer.Chunk("答二。", null, null, null, "stop"));
        String placeholderId = service.regenerate(conversation.id());
        awaitIdle(conversation);

        assertEquals(2, conversation.size(), "重新生成应替换旧回答而不是追加");
        assertEquals(ChatMessage.USER, conversation.messages().getFirst().role());
        ChatMessage regenerated = conversation.find(placeholderId);
        assertNotNull(regenerated);
        assertEquals("答二。", regenerated.content());
        ChatMessage last = conversation.lastMessage();
        assertNotNull(last);
        assertEquals("答二。", last.content());
    }

    @Test
    void truncateRemovesMessagesFromTargetOnwards() {
        streamer.response = Flux.just(new ChatStreamer.Chunk("答一。", null, null, null, "stop"));
        Conversation conversation = service.create(Mode.CHAT, false);
        service.send(conversation.id(), "第一问");
        awaitIdle(conversation);
        assertEquals(2, conversation.size());
        // send 返回的是助手占位 id；编辑重发要截断的是用户消息
        String userId = conversation.messages().getFirst().id();

        service.truncateFrom(conversation.id(), userId);

        assertEquals(0, conversation.size());
        assertEquals(404, assertThrows(BusinessException.class,
                () -> service.truncateFrom(conversation.id(), "m不存在")).getCode());
    }

    @Test
    void deleteThenRestore() {
        Conversation conversation = service.create(Mode.CHAT, false);
        service.delete(conversation.id());

        assertEquals(404, assertThrows(BusinessException.class,
                () -> store.require(conversation.id())).getCode());

        assertEquals(conversation.id(), service.restore(conversation.id()).id());
        assertEquals(conversation.id(), store.require(conversation.id()).id());
    }

    @Test
    void regenerateWithoutUserMessageIsRejected() {
        Conversation conversation = service.create(Mode.CHAT, false);

        assertEquals(400, assertThrows(BusinessException.class,
                () -> service.regenerate(conversation.id())).getCode());
        assertEquals(0, conversation.size(), "被拒绝的重新生成不得向空会话写入任何消息");
        assertTrue(streamer.requests.isEmpty());
    }

    private static void awaitIdle(Conversation conversation) {
        await(() -> !conversation.isGenerating());
    }

    private void stopAndAwait(Conversation conversation) {
        await(() -> service.stop(conversation.id()));
        awaitIdle(conversation);
    }

    /** 轮询等待条件成立（生成跑在虚拟线程里，不能用固定 sleep 猜时间） */
    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("等待超时：生成流程没有在 5 秒内收敛");
            }
            // 让出 CPU 给生成虚拟线程；纯 onSpinWait 轮询会跟被测线程抢载体线程
            java.util.concurrent.locks.LockSupport.parkNanos(5_000_000L);
        }
    }

    // ------------------------------------------------------------------ 辅助
    @NullMarked
    private static final class RecordingStreamer implements ChatStreamer {

        private final List<Request> requests = new CopyOnWriteArrayList<>();
        private volatile Flux<Chunk> response = Flux.empty();

        @Override
        public Flux<Chunk> stream(Request request) {
            requests.add(request);
            return response;
        }
    }
}
