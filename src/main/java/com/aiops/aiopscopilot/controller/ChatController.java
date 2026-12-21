package com.aiops.aiopscopilot.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServletResponse;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.aiops.aiopscopilot.common.audit.AuditLogger;
import com.aiops.aiopscopilot.common.exception.BusinessException;
import com.aiops.aiopscopilot.common.result.Result;
import com.aiops.aiopscopilot.service.chat.AssetEventBus;
import com.aiops.aiopscopilot.service.chat.AssetKey;
import com.aiops.aiopscopilot.service.chat.AssetService;
import com.aiops.aiopscopilot.service.chat.ChatMessage;
import com.aiops.aiopscopilot.service.chat.ChatService;
import com.aiops.aiopscopilot.service.chat.Conversation;
import com.aiops.aiopscopilot.service.chat.Conversation.Mode;
import com.aiops.aiopscopilot.service.chat.ConversationStore;
import com.aiops.aiopscopilot.service.chat.InteractiveTraffic;

import reactor.core.publisher.Flux;

import tools.jackson.databind.ObjectMapper;

/**
 * AIOps Copilot 前端 API：自由对话 / 知识库问答 / 运维问答 / 智能客服共用一套"会话 + 消息"模型。
 * <p>
 * 分工：REST 负责会话与消息的增删改查、发送、停止、重生成、截断；生成过程在
 * {@link ChatService} 的虚拟线程里独立推进，{@code /stream} 只是旁路播报当前快照。
 * 因此手机锁屏、切后台、换设备打开同一会话都不会中断生成，重连也不会重复触发模型调用。
 * <p>
 * SSE 事件契约（EventSource 只消费具名事件，不再靠裸文本拼接猜结构）：
 * <ul>
 *   <li>{@code meta} — 会话/消息 id、模式、巡检让路状态（一次性）</li>
 *   <li>{@code snapshot} — 当前完整正文 + 思考 + finish + 来源 + stats；客户端整体覆盖渲染</li>
 *   <li>{@code idle} — 会话当前没有在途生成（快速结束，客户端用已有会话数据渲染）</li>
 *   <li>{@code error} — 会话不存在等无法以 HTTP 状态表达的错误</li>
 * </ul>
 * 快照在内容变化时立即推送，静默期每 10 秒补一帧保活；finish 离开 streaming 的那一帧
 * 就是终点，服务端随即结束流。
 */
@RestController
@RequestMapping("/api/chat")
@NullMarked
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);
    /** 快照轮询间隔：模型 token 到达不是均匀的，250ms 足够"逐字"观感，又不会把 SSE 压成洪水 */
    static final Duration SNAPSHOT_INTERVAL = Duration.ofMillis(250);
    /** 静默期保活：每 40 个 tick（约 10 秒）即使内容没变也发一帧，防代理掐空闲连接 */
    private static final long KEEPALIVE_TICKS = 40;
    /** 资产 SSE 静默保活：事件很低频，15 秒一帧注释即可维持代理连接 */
    private static final Duration ASSET_KEEPALIVE_INTERVAL = Duration.ofSeconds(15);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ChatService chatService;
    private final ConversationStore conversationStore;
    private final AssetService assetService;
    private final AssetEventBus assetEvents;
    private final InteractiveTraffic traffic;
    private final AuditLogger auditLogger;

    public ChatController(ChatService chatService,
                          ConversationStore conversationStore,
                          AssetService assetService,
                          AssetEventBus assetEvents,
                          InteractiveTraffic traffic,
                          AuditLogger auditLogger) {
        this.chatService = chatService;
        this.conversationStore = conversationStore;
        this.assetService = assetService;
        this.assetEvents = assetEvents;
        this.traffic = traffic;
        this.auditLogger = auditLogger;
    }

    // ------------------------------------------------------------------ 分模式助手头像

    /** 四种模式的头像版本集合；只返回已设置的头像，未设置的模式由前端显示默认字母。 */
    @GetMapping("/assistant/avatars/meta")
    public Result<AssistantAvatarsMeta> assistantAvatarsMeta() {
        return Result.success(new AssistantAvatarsMeta(assistantAvatarVersions()));
    }

    @PostMapping(value = "/assistant/avatars/{mode}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<String> uploadModeAssistantAvatar(@PathVariable("mode") String mode,
                                                    @RequestParam("file") MultipartFile file) {
        AssetKey key = modeAvatarKey(mode);
        String version = assetService.save(key, file);
        auditLogger.configChanged("assistant-avatar", "upload", key.ownerId(), "avatar");
        return Result.success(version);
    }

    @DeleteMapping("/assistant/avatars/{mode}")
    public Result<Void> deleteModeAssistantAvatar(@PathVariable("mode") String mode) {
        AssetKey key = modeAvatarKey(mode);
        assetService.delete(key);
        auditLogger.configChanged("assistant-avatar", "delete", key.ownerId(), "avatar");
        return Result.success();
    }

    @GetMapping(value = "/assistant/avatars/{mode}", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> modeAssistantAvatar(@PathVariable("mode") String mode) {
        return avatarPngResponse(modeAvatarKey(mode));
    }

    private static AssetKey modeAvatarKey(String mode) {
        String normalized = mode.trim().toLowerCase(Locale.ROOT);
        if (!AssetKey.isValidAssistantMode(normalized)) {
            throw new BusinessException(400, "mode 只能是 rag / chat / ops / cs");
        }
        return AssetKey.assistantAvatar(normalized);
    }

    private Map<String, String> assistantAvatarVersions() {
        Map<String, String> versions = new LinkedHashMap<>();
        for (String mode : AssetKey.ASSISTANT_MODES) {
            String version = assetService.version(AssetKey.assistantAvatar(mode));
            if (version != null) versions.put(mode, version);
        }
        return versions;
    }

    private ResponseEntity<byte[]> avatarPngResponse(AssetKey key) {
        Optional<Path> file = assetService.file(key);
        if (file.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        String version = assetService.version(key);
        try {
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_PNG)
                    .cacheControl(CacheControl.noCache().cachePrivate())
                    .eTag(version == null ? "\"\"" : "\"" + version + "\"")
                    .body(Files.readAllBytes(file.get()));
        } catch (IOException e) {
            log.warn("[ChatController] 助手头像读取失败：{}", e.toString(), e);
            throw new BusinessException(500, "助手头像读取失败，请稍后重试");
        }
    }

    // ------------------------------------------------------------------ 资产事件

    /**
     * 跨设备资产失效流：只推版本号，不推图片。客户端收到后按 ownerType/ownerId/slot
     * 局部 patch，不再做任何定时轮询。
     */
    @GetMapping(value = "/assets/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> assetStream(HttpServletResponse response) {
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        ServerSentEvent<String> hello = event("hello", new AssetHello(
                assetEvents.currentRevision(),
                assistantAvatarVersions(),
                Instant.now().toString()));
        Flux<ServerSentEvent<String>> changes = assetEvents.stream().map(change -> event("asset", change));
        Flux<ServerSentEvent<String>> heartbeat = Flux.interval(ASSET_KEEPALIVE_INTERVAL)
                .map(tick -> ServerSentEvent.<String>builder().comment("ping").build());
        // 三个流必须同时订阅：concat 要等 hello 写完后才订阅 changes，
        // 客户端刚连上就上传时可能漏掉第一条资产事件。
        return Flux.merge(Flux.just(hello), changes, heartbeat);
    }

    // ------------------------------------------------------------------ 会话

    @PostMapping("/conversations")
    public Result<ConversationView> create(@RequestBody CreateRequest request) {
        Mode mode = Mode.fromJson(request.mode());
        if (mode == null) {
            throw new BusinessException(400, "mode 只能是 chat / rag / ops / cs");
        }
        // 默认走快通道（qwen 关闭思考链）：RAG 只是检索后作答，qwen 已足够；
        // 只有显式 deep=true 才走深度通道。运维与智能客服固定快通道由 ChatService.create 统一收敛。
        boolean deep = Boolean.TRUE.equals(request.deep());
        Conversation conversation = chatService.create(mode, deep);
        return Result.success(view(conversation));
    }

    @GetMapping("/conversations")
    public Result<List<SummaryView>> list() {
        List<SummaryView> views = new ArrayList<>();
        for (Conversation conversation : conversationStore.list()) {
            views.add(new SummaryView(conversation.id(), conversation.mode().json(), conversation.title(),
                    conversation.isGenerating(), conversation.updatedAt().toString(), conversation.size()));
        }
        return Result.success(List.copyOf(views));
    }

    @GetMapping("/conversations/{id}")
    public Result<ConversationView> get(@PathVariable("id") String id) {
        return Result.success(view(conversationStore.require(id)));
    }

    /** 用户点开某个会话时调用：只刷新最近活动时间，不改变会话内容。 */
    @PostMapping("/conversations/{id}/touch")
    public Result<Void> touch(@PathVariable("id") String id) {
        conversationStore.touch(id);
        return Result.success();
    }

    /** 会话内切换深度推理：无需新建对话，保留当前上下文，对下一条及后续回复生效 */
    @PutMapping("/conversations/{id}/deep")
    public Result<ConversationView> updateDeep(@PathVariable("id") String id,
                                               @RequestBody DeepRequest request) {
        return Result.success(view(chatService.updateDeep(id, Boolean.TRUE.equals(request.deep()))));
    }

    @DeleteMapping("/conversations/{id}")
    public Result<Void> delete(@PathVariable("id") String id) {
        chatService.delete(id);
        return Result.success();
    }

    @PostMapping("/conversations/{id}/restore")
    public Result<ConversationView> restore(@PathVariable("id") String id) {
        return Result.success(view(chatService.restore(id)));
    }

    // ------------------------------------------------------------------ 消息

    @PostMapping("/conversations/{id}/messages")
    public Result<MessageCreated> send(@PathVariable("id") String id, @RequestBody SendRequest request) {
        return Result.success(new MessageCreated(chatService.send(id, request.message())));
    }

    @PostMapping("/conversations/{id}/stop")
    public Result<Boolean> stop(@PathVariable("id") String id) {
        return Result.success(chatService.stop(id));
    }

    @PostMapping("/conversations/{id}/regenerate")
    public Result<MessageCreated> regenerate(@PathVariable("id") String id) {
        return Result.success(new MessageCreated(chatService.regenerate(id)));
    }

    @PostMapping("/conversations/{id}/messages/{messageId}/truncate")
    public Result<Void> truncate(@PathVariable("id") String id, @PathVariable("messageId") String messageId) {
        chatService.truncateFrom(id, messageId);
        return Result.success();
    }

    // ------------------------------------------------------------------ 流式快照

    @GetMapping(value = "/conversations/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(@PathVariable("id") String id, HttpServletResponse response) {
        // SSE 响应头默认不带 charset；提前声明，避免浏览器中文乱码
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        Conversation conversation;
        try {
            conversation = conversationStore.require(id);
        } catch (BusinessException e) {
            // SSE 端点抛 BusinessException 会因内容协商退化为 406，这里收敛成 error 事件
            return Flux.just(event("error", Map.of("message", e.getMessage())));
        }

        ChatMessage target = lastAssistant(conversation.messages());
        ServerSentEvent<String> meta = event("meta", new MetaView(
                conversation.id(), target == null ? "" : target.id(), conversation.mode().json(),
                conversation.title(), conversation.deep(),
                traffic.isInspectionRunning(), traffic.isYielding(), traffic.inFlight()));

        if (target == null) {
            return Flux.just(meta, event("idle", Map.of("conversationId", conversation.id())));
        }
        if (!target.isStreaming()) {
            return Flux.just(meta, event("snapshot", snapshotOf(conversation, target.id())));
        }

        AtomicReference<@Nullable SnapshotView> last = new AtomicReference<>();
        // 首帧立即推送（tick 0），之后每 250ms 一帧；interval 从 0 计数，
        // 整体 +1 保证编号单调，否则第二个 0 会命中保活分支、绕过去重推一帧重复快照
        Flux<ServerSentEvent<String>> snapshots = Flux.concat(Flux.just(0L),
                        Flux.interval(SNAPSHOT_INTERVAL).map(i -> i + 1))
                .map(tick -> new Tick(tick, snapshotOf(conversation, target.id())))
                .filter(tick -> tick.index() % KEEPALIVE_TICKS == 0 || !tick.snapshot().equals(last.get()))
                .doOnNext(tick -> last.set(tick.snapshot()))
                .map(Tick::snapshot)
                .takeUntil(snapshot -> !ChatMessage.STREAMING.equals(snapshot.finish()))
                .map(snapshot -> event("snapshot", snapshot));
        return Flux.concat(Flux.just(meta), snapshots);
    }

    // ------------------------------------------------------------------ 视图与序列化

    private static @Nullable ChatMessage lastAssistant(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (!messages.get(i).isUser()) {
                return messages.get(i);
            }
        }
        return null;
    }

    private ConversationView view(Conversation conversation) {
        List<MessageView> messages = new ArrayList<>();
        for (ChatMessage message : conversation.messages()) {
            messages.add(messageView(message));
        }
        return new ConversationView(conversation.id(), conversation.mode().json(), conversation.title(),
                conversation.deep(), conversation.isGenerating(), conversation.updatedAt().toString(),
                List.copyOf(messages), traffic.isInspectionRunning(), traffic.isYielding());
    }

    private static MessageView messageView(ChatMessage message) {
        return new MessageView(message.id(), message.role(), message.content(), message.finish(),
                message.reasoning(), message.error(), message.sources(), message.retrievalMiss(),
                message.model(), message.stats(), message.createdAt().toString());
    }

    /** 快照：客户端对正文/思考整体覆盖，不做增量拼接，天然免疫丢包与乱序 */
    private static SnapshotView snapshotOf(Conversation conversation, String messageId) {
        ChatMessage message = conversation.find(messageId);
        if (message == null) {
            return new SnapshotView(messageId, "", null, ChatMessage.ERROR, "消息已被清理，请刷新对话",
                    null, false, null);
        }
        if (message.isStreaming() && !conversation.isGenerating()) {
            // 兜底：生成线程异常退出但没来得及收敛占位（正常路径不会走到）
            return new SnapshotView(messageId, message.content(), message.reasoning(), ChatMessage.ERROR,
                    "生成已中断，请重新生成", message.sources(), false, message.stats());
        }
        return new SnapshotView(messageId, message.content(), message.reasoning(), message.finish(),
                message.error(), message.sources(), message.retrievalMiss(), message.stats());
    }

    private static ServerSentEvent<String> event(String name, Object payload) {
        return ServerSentEvent.builder(MAPPER.writeValueAsString(payload)).event(name).build();
    }

    // ------------------------------------------------------------------ 请求/响应体

    public record CreateRequest(@Nullable String mode, @Nullable Boolean deep) {
    }

    public record DeepRequest(@Nullable Boolean deep) {
    }

    /** 分模式助手头像版本：key 为 rag / chat / ops / cs，未设置的模式不出现在 map 中。 */
    public record AssistantAvatarsMeta(Map<String, String> versions) {
    }

    /** 资产流首帧：客户端断线重连后据此做一次全量版本对账，不依赖轮询。 */
    public record AssetHello(long revision, Map<String, String> assistantAvatarVersions, String at) {
    }

    public record SendRequest(@Nullable String message) {
    }

    public record MessageCreated(String messageId) {
    }

    public record MessageView(String id, String role, String content, String finish, @Nullable String reasoning,
                              @Nullable String error, @Nullable List<String> sources, boolean retrievalMiss,
                              @Nullable String model, ChatMessage.@Nullable Stats stats, String createdAt) {
    }

    public record ConversationView(String id, String mode, String title, boolean deep, boolean generating,
                                   String updatedAt, List<MessageView> messages,
                                   boolean inspectionRunning, boolean yielding) {
    }

    public record SummaryView(String id, String mode, String title, boolean generating, String updatedAt,
                              int messageCount) {
    }

    public record MetaView(String conversationId, String messageId, String mode, String title, boolean deep,
                           boolean inspectionRunning, boolean yielding, int inFlight) {
    }

    public record SnapshotView(String messageId, String content, @Nullable String reasoning, String finish,
                               @Nullable String error, @Nullable List<String> sources, boolean retrievalMiss,
                               ChatMessage.@Nullable Stats stats) {
    }

    private record Tick(long index, SnapshotView snapshot) {
    }
}