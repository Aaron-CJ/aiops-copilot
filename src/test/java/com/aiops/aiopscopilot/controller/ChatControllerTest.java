package com.aiops.aiopscopilot.controller;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import javax.imageio.ImageIO;

import jakarta.servlet.http.HttpServletResponse;

import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.mock.web.MockMultipartFile;

import com.aiops.aiopscopilot.common.audit.AuditLogger;
import com.aiops.aiopscopilot.common.exception.BusinessException;
import com.aiops.aiopscopilot.service.KnowledgeRetriever;
import com.aiops.aiopscopilot.service.MetricsService;
import com.aiops.aiopscopilot.service.chat.AssetEventBus;
import com.aiops.aiopscopilot.service.chat.AssetKey;
import com.aiops.aiopscopilot.service.chat.AssetService;
import com.aiops.aiopscopilot.service.chat.ChatService;
import com.aiops.aiopscopilot.service.chat.ChatStreamer;
import com.aiops.aiopscopilot.service.chat.Conversation;
import com.aiops.aiopscopilot.service.chat.ConversationStore;
import com.aiops.aiopscopilot.service.chat.InteractiveTraffic;
import com.aiops.aiopscopilot.service.chat.AssistantAvatarStore;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * AIOps Copilot HTTP 契约（纯单测，不起 Spring 容器）：会话创建默认值、分模式助手头像、
 * SSE 的 meta/snapshot/idle/error 四种事件。
 * <p>
 * SSE 契约是前端的唯一数据来源：meta 告诉客户端会话/让路状态，snapshot 是完整正文
 * （客户端整体覆盖，天然免疫乱序），空闲会话必须快速回 idle 而不是挂住连接。
 */
class ChatControllerTest {

    @TempDir
    Path tempDir;

    private final ConversationStore conversationStore = new ConversationStore();
    private final RecordingStreamer streamer = new RecordingStreamer();
    private final KnowledgeRetriever retriever = mock(KnowledgeRetriever.class);
    private final MetricsService metrics = new MetricsService(new SimpleMeterRegistry());
    private final InteractiveTraffic traffic = new InteractiveTraffic(0);
    private AssistantAvatarStore avatarStore;
    private AssetService assetService;
    private AssetEventBus assetEvents;
    private ChatService chatService;
    private ChatController controller;

    private final HttpServletResponse response = mock(HttpServletResponse.class);

    @BeforeEach
    void setUpStores() {
        avatarStore = new AssistantAvatarStore(tempDir.resolve("avatars").toString());
        assetEvents = new AssetEventBus();
        assetService = new AssetService(avatarStore, assetEvents);
        chatService = new ChatService(conversationStore, streamer, retriever, metrics,
                traffic, "qwen3:8b", "deepseek-r1:8b", 30, 60);
        controller = new ChatController(chatService, conversationStore,
                assetService, assetEvents, traffic, new AuditLogger());
    }

    // ------------------------------------------------------------------ 会话创建

    @Test
    void ragAndChatDefaultToFast() {
        assertFalse(controller.create(new ChatController.CreateRequest("rag", null))
                .getData().deep(), "RAG 默认快通道，qwen 关闭思考链已足够");
        assertFalse(controller.create(new ChatController.CreateRequest("chat", null))
                .getData().deep());
        assertTrue(controller.create(new ChatController.CreateRequest("chat", true))
                .getData().deep(), "显式 deep=true 时自由对话也走深度通道");
        assertTrue(controller.create(new ChatController.CreateRequest("rag", true))
                .getData().deep(), "显式 true 时 RAG 仍可走深度通道");
    }

    @Test
    void deepCanBeToggledInExistingConversation() {
        ChatController.ConversationView conversation = controller
                .create(new ChatController.CreateRequest("rag", null)).getData();

        ChatController.ConversationView deep = controller
                .updateDeep(conversation.id(), new ChatController.DeepRequest(true)).getData();
        assertTrue(deep.deep(), "聊天页输入区切换后应原地进入深度通道");
        assertEquals(0, deep.messages().size(), "切换不应新建会话或丢失上下文");

        ChatController.ConversationView fast = controller
                .updateDeep(conversation.id(), new ChatController.DeepRequest(false)).getData();
        assertFalse(fast.deep(), "同一会话可随时切回快通道");
    }

    @Test
    void deepToggleRejectsFixedChannelMode() {
        ChatController.ConversationView ops = controller
                .create(new ChatController.CreateRequest("ops", null)).getData();
        assertEquals(400, assertThrows(BusinessException.class,
                () -> controller.updateDeep(ops.id(), new ChatController.DeepRequest(true))).getCode());
    }

    @Test
    void opsAlwaysUsesFastChannel() {
        var view = controller.create(new ChatController.CreateRequest("ops", true)).getData();
        assertEquals("ops", view.mode());
        assertFalse(view.deep(), "运维工具通道固定快模型，显式 true 也不能切 r1");
    }

    @Test
    void customerServiceAlwaysUsesFastChannel() {
        var view = controller.create(new ChatController.CreateRequest("cs", true)).getData();

        assertEquals("cs", view.mode());
        assertFalse(view.deep(), "智能客服固定快模型，显式 true 也不能切 r1");
        assertEquals(0, view.messages().size());
    }

    @Test
    void invalidOrLegacyModeYieldsBusinessError() {
        assertEquals(400, assertThrows(BusinessException.class,
                () -> controller.create(new ChatController.CreateRequest("bogus", null))).getCode());
        assertEquals(400, assertThrows(BusinessException.class,
                () -> controller.create(new ChatController.CreateRequest("rp", null))).getCode());
    }

    // ------------------------------------------------------------------ 分模式助手头像

    @Test
    void modeAssistantAvatarsAreIndependentAndRejectUnknownMode() throws Exception {
        assertTrue(controller.assistantAvatarsMeta().getData().versions().isEmpty(), "初始四个模式都没有头像");

        String ragVersion = controller.uploadModeAssistantAvatar("rag",
                new MockMultipartFile("file", "rag.png", "image/png", pngBytes(256, 256))).getData();
        assertNotNull(ragVersion);
        assertEquals(ragVersion, controller.assistantAvatarsMeta().getData().versions().get("rag"));
        assertNull(controller.assistantAvatarsMeta().getData().versions().get("chat"));
        assertEquals(200, controller.modeAssistantAvatar("rag").getStatusCode().value());
        assertEquals(404, controller.modeAssistantAvatar("chat").getStatusCode().value());

        String opsVersion = controller.uploadModeAssistantAvatar("ops",
                new MockMultipartFile("file", "ops.png", "image/png", pngBytes(128, 128))).getData();
        assertNotNull(opsVersion);
        assertTrue(String.valueOf(controller.modeAssistantAvatar("rag").getHeaders().getETag()).contains(ragVersion));
        assertEquals(opsVersion, controller.assistantAvatarsMeta().getData().versions().get("ops"));

        controller.deleteModeAssistantAvatar("rag");
        assertNull(controller.assistantAvatarsMeta().getData().versions().get("rag"));
        assertEquals(404, controller.modeAssistantAvatar("rag").getStatusCode().value());
        assertEquals(opsVersion, controller.assistantAvatarsMeta().getData().versions().get("ops"),
                "删除 RAG 头像不能影响 OPS 头像");

        BusinessException invalid = assertThrows(BusinessException.class,
                () -> controller.uploadModeAssistantAvatar("rp",
                        new MockMultipartFile("file", "rp.png", "image/png", pngBytes(64, 64))));
        assertEquals(400, invalid.getCode());
    }

    private static byte[] pngBytes(int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(new Color(60, 110, 180));
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ SSE

    @Test
    void emptyConversationStreamEmitsMetaThenIdle() {
        Conversation conversation = chatService.create(Conversation.Mode.CHAT, false);

        List<ServerSentEvent<String>> events = controller.stream(conversation.id(), response)
                .collectList().block(Duration.ofSeconds(5));

        assertNotNull(events);
        assertEquals(List.of("meta", "idle"), events.stream().map(ServerSentEvent::event).toList());
    }

    @Test
    void finishedConversationStreamEmitsSingleSnapshot() {
        streamer.response = Flux.just(new ChatStreamer.Chunk("答。", null, 1, 2, "stop"));
        Conversation conversation = chatService.create(Conversation.Mode.CHAT, false);
        chatService.send(conversation.id(), "问");
        awaitIdle(conversation);

        List<ServerSentEvent<String>> events = controller.stream(conversation.id(), response)
                .collectList().block(Duration.ofSeconds(5));

        assertNotNull(events);
        assertEquals(List.of("meta", "snapshot"), events.stream().map(ServerSentEvent::event).toList());
        String data = events.get(1).data();
        assertNotNull(data);
        assertTrue(data.contains("\"finish\":\"stop\""), data);
        assertTrue(data.contains("\"content\":\"答。\""), data);
    }

    @Test
    void streamingConversationStreamEmitsSnapshotBeforeFinish() {
        streamer.response = Flux.never();
        Conversation conversation = chatService.create(Conversation.Mode.CHAT, false);
        chatService.send(conversation.id(), "问");

        List<ServerSentEvent<String>> events = controller.stream(conversation.id(), response)
                .take(2).collectList().block(Duration.ofSeconds(5));

        assertNotNull(events);
        assertEquals(List.of("meta", "snapshot"), events.stream().map(ServerSentEvent::event).toList());
        String data = events.get(1).data();
        assertNotNull(data);
        assertTrue(data.contains("\"finish\":\"streaming\""), data);

        await(() -> chatService.stop(conversation.id()));
        awaitIdle(conversation);
    }

    @Test
    void unknownConversationStreamEmitsErrorEventInsteadOf406() {
        List<ServerSentEvent<String>> events = controller.stream("c不存在", response)
                .collectList().block(Duration.ofSeconds(5));

        assertNotNull(events);
        assertEquals(1, events.size());
        assertEquals("error", events.getFirst().event());
        String data = events.getFirst().data();
        assertNotNull(data);
        assertTrue(data.contains("对话不存在"), data);
    }

    @Test
    void assetStreamEmitsHelloThenFirstAssetEvent() {
        List<ServerSentEvent<String>> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        reactor.core.Disposable subscription = controller.assetStream(response)
                .take(2)
                .subscribe(events::add);

        // 紧接订阅就发布：验证 changes 流和 hello 是同时订阅的，不会漏掉第一条资产事件
        assetEvents.publish(AssetKey.assistantAvatar("rag"), "test-version", false);
        await(() -> events.size() >= 2);
        subscription.dispose();

        assertEquals("hello", events.get(0).event());
        assertEquals("asset", events.get(1).event());
        String data = events.get(1).data();
        assertNotNull(data);
        assertTrue(data.contains("\"ownerType\":\"profile\""), data);
        assertTrue(data.contains("\"ownerId\":\"assistant-rag\""), data);
        assertFalse(data.contains("\"scope\""), "事件中不应再携带 scope 字段");
    }

    @Test
    void deleteAndRestoreThroughController() {
        Conversation conversation = chatService.create(Conversation.Mode.CHAT, false);
        controller.delete(conversation.id());

        assertEquals(404, assertThrows(BusinessException.class,
                () -> controller.get(conversation.id())).getCode());

        assertEquals(conversation.id(), controller.restore(conversation.id()).getData().id());
        assertEquals(conversation.id(), controller.get(conversation.id()).getData().id());
    }

    // ------------------------------------------------------------------ 辅助

    private static void awaitIdle(Conversation conversation) {
        await(() -> !conversation.isGenerating());
    }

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

    /** 控制器测试只关心响应流：记录请求列表从未被读取，不保留这份冗余状态 */
    @NullMarked
    private static final class RecordingStreamer implements ChatStreamer {

        private volatile Flux<Chunk> response = Flux.empty();

        @Override
        public Flux<Chunk> stream(Request request) {
            return response;
        }
    }
}