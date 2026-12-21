package com.aiops.aiopscopilot.config;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.setup.OpenAiSetup;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import com.aiops.aiopscopilot.service.MetricsService;
import com.aiops.aiopscopilot.service.chat.ChatPrompts;
import com.aiops.aiopscopilot.service.chat.DeepChatGateway;
import com.aiops.aiopscopilot.tool.PrometheusTool;
import com.aiops.aiopscopilot.tool.SystemHealthTools;
import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientAsync;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;

/**
 * ChatClient 与模型通道网关的装配中心——项目"远程优先 + 本地兜底"架构的入口：
 * <ul>
 *   <li>{@link #deepseekChatClient}：本地 deepseek-r1:8b 深度通道，开思考链；
 *       作为 {@link #deepChatGateway} 的本地兜底，服务会话深度模式、RAG 检索问答与异步深度诊断</li>
 *   <li>{@link #qwenChatClient}：本地 qwen3:8b 快通道，关思考链、不挂工具；
 *       作为快速/巡检网关的本地兜底（默认智谱 glm-4.7-flash → glm-4-flash-250414 → 本地 qwen3）</li>
 *   <li>{@link #opsAgentClient}：同样 qwen3:8b 关思考链，但挂 PrometheusTool +
 *       SystemHealthTools，作为 OPS 交互问答网关的本地兜底</li>
 *   <li>配置 {@code aiops.models.zhipu.api-key} 时额外装配智谱 ChatModel/ChatClient，
 *       快速、巡检、OPS 与深度通道均按“主模型 → 降级模型 → 本地 Ollama（若开启）”回落</li>
 * </ul>
 * Builder 由 spring-ai-starter-model-ollama 按 application.yml 自动注入
 * （base-url、默认模型），这里只做按通道差异化的覆盖。
 */
@Configuration
@EnableConfigurationProperties({TargetsProperties.class, ZhipuProperties.class})
public class AiConfig {

    private static final Logger log = LoggerFactory.getLogger(AiConfig.class);

    /**
     * 自定义 OllamaApi：给 REST（.call() 同步推理）路径装上连接级超时（2026-11-13）。
     * <p>
     * 自动装配的 OllamaApi 用默认请求工厂，<b>读超时为无限</b>——Ollama 进程僵死（接受连接
     * 但不响应）时，巡检/深度诊断的 {@code future.get(90s/15min)} 超时只中断"等待"，
     * {@code future.cancel} 断不了底层 HTTP，底层虚拟线程挂死在无超时的读取上：
     * 巡检每分钟超时一次 ⇒ 每分钟泄漏 1 个卡死线程，Ollama 恢复前只进不出。
     * <p>
     * 取值：连接 10s（Ollama 宕机 = 秒级拒连，黑洞地址 10s 打断，叠加 1 次框架重试仍在
     * 90s 巡检预算内）；读超时默认 16m = 深度诊断 15min 硬超时 + 1min 余量——
     * 合法推理（r1 长思考链实测可达 15 分钟）绝不被截断。
     * 注意卡死调用的终结上界不是单次读超时 16 分钟，而是读超时 × 框架尝试次数
     * （{@code spring.ai.retry.max-attempts=1} 即初次 + 1 次重试）≈ 32 分钟——读超时异常
     * 在框架重试白名单内，每次重试重新计时；DiagnosisService 的僵尸宽限
     * （{@code aiops.diagnosis.zombie-grace-minutes}）按该上界配置（2026-11-14 语义修正）。
     * 可经 {@code aiops.ollama.rest-read-timeout} 覆盖。
     * <p>
     * 流式路径（/api/chat 的会话 SSE）不在此设超时：流式增量返回数据，
     * 对流式连接强行设响应超时反而会误杀长思考的合法停顿。
     * 异步超时实测（2026-11-14，Boot 4.1 / Framework 7 / Tomcat 11，未配置
     * spring.mvc.async.request-timeout）：不会被"30 秒默认值"切断——连续数据流存活 4 分钟、
     * 全程静默（r1 思考期）存活 5 分钟，均无 AsyncRequestTimeout；该默认行为随栈版本可能
     * 变化，如需钉死可显式配置 spring.mvc.async.request-timeout。
     * <p>
     * 本 Bean 声明后自动顶替自动装配（OllamaApiAutoConfiguration 为
     * {@code @ConditionalOnMissingBean}），chat / embedding 两个模型共用同一超时基线。
     * responseErrorHandler 与自动装配保持一致（RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER），
     * 4xx/5xx 的重试语义不因本 Bean 改变。
     */
    @Bean
    public OllamaApi ollamaApi(
            @Value("${spring.ai.ollama.base-url:http://localhost:11434}") String baseUrl,
            @Value("${aiops.ollama.rest-read-timeout:16m}") Duration restReadTimeout) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
        factory.setReadTimeout(restReadTimeout);
        return OllamaApi.builder()
                .baseUrl(baseUrl)
                .restClientBuilder(RestClient.builder().requestFactory(factory))
                .webClientBuilder(WebClient.builder())
                .responseErrorHandler(RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER)
                .build();
    }

    /**
     * 深度通道：使用 yml 默认模型 deepseek-r1:8b（思考链默认开启），
     * 作为 deepChatGateway 的本地兜底，服务会话深度模式、RAG 与异步深度诊断。
     * 显式命名 Bean，多个 ChatClient 并存时各处用 @Qualifier 精确注入。
     */
    @Bean
    public ChatClient deepseekChatClient(OllamaChatModel ollamaChatModel) {
        // 不能注入 ChatClient.Builder：配了远程模型后容器里有两个 ChatModel，
        // Spring AI 的 builder 自动装配会因“expected single matching bean”启动失败。
        return ChatClient.builder(ollamaChatModel).build();
    }

    /**
     * 巡检专用 ChatClient（供 OpsScheduler）。
     * <p>
     * 1) {@code defaultOptions} 覆盖为配置的快速模型并 disableThinking()（混合思考模型默认开思考链，
     *    巡检只要结构化结论，关闭后响应快数倍）；
     * 2) <b>刻意不注册任何工具</b>：巡检指标由调度器通过
     *    {@code PrometheusTool.querySnapshot(target)} 对目标列表逐个预拉后直接塞进 Prompt，
     *    模型只负责"看快照→判异常→输出 JSON"。挂工具 schema 会让每次巡检平白多带
     *    几百 token 的工具描述，还可能诱导模型发起多余的工具调用往返。
     *    工具能力只挂在 {@link #opsAgentClient} 上。
     */
    @Bean
    public ChatClient qwenChatClient(OllamaChatModel ollamaChatModel,
                                     @Value("${aiops.models.fast}") String fastModel) {
        return ChatClient.builder(ollamaChatModel)
                .defaultOptions(OllamaChatOptions.builder()
                        .model(fastModel)
                        .disableThinking())
                .build();
    }

    /**
     * 巡检网关：默认与快速通道同一条远程优先→本地 qwen3 兜底链；
     * {@code aiops.inspection.use-remote=false} 可显式强制本地巡检（纯离线/省远程额度）。
     * 远程全挂且本地兜底启用时回落本地；本地兜底也关闭时由调度器走硬阈值兜底。
     */
    @Bean
    public DeepChatGateway inspectionChatGateway(@Qualifier("qwenChatClient") ChatClient localFast,
                                                 @Value("${aiops.models.fast}") String fastModel,
                                                 @Value("${aiops.models.local-fallback-enabled:true}") boolean localFallbackEnabled,
                                                 @Value("${aiops.inspection.use-remote:true}") boolean useRemote,
                                                 ZhipuProperties props,
                                                 Map<String, ChatClient> chatClients,
                                                 MetricsService metricsService) {
        if (!useRemote && localFallbackEnabled) {
            log.info("[AiConfig] 巡检通道 provider=ollama model={}（强制本地，远程优先已关闭）", fastModel);
            return new DeepChatGateway(new DeepChatGateway.Backend("ollama", fastModel, localFast,
                    OllamaChatOptions.builder().model(fastModel).disableThinking()), List.of(),
                    (from, to, reason) -> metricsService.recordModelFallback("inspection", from, to, reason));
        }
        return buildFastGateway("inspection", localFast, fastModel, localFallbackEnabled,
                props, chatClients, metricsService);
    }

    /**
     * 智能运维交互问答 Agent（/api/chat 的 OPS 模式专用）。
     * <p>
     * 1) 模型用配置的快速模型并关闭思考：深度模型（deepseek-r1:8b）在纯 CPU 下思考链过长，
     *    同步链路实测 1.7-6.6 分钟（简单 RAG 问答约 1.7 分钟、中等 RAG 综合约 6.3 分钟、
     *    复杂故障诊断约 2.5 分钟、超复杂 SOP 决策约 6.6 分钟），远超同步 HTTP 120 秒超时，交互式接口无法接受；
     *    巡检与交互统一同一模型还能避免 Ollama 单模型驻留时两模型反复"卸载→重载"（Ollama 经验值每次约 10-30 秒，本项目未单独测）；
     * 2) 注册 {@link PrometheusTool}（时序数据）+ {@link SystemHealthTools}（瞬时本地状态），
     *    交互场景模型需要自主决定调用哪个工具；
     * 3) defaultSystem 强调"必须调工具拿真实数据"——防幻觉的关键：
     *    曾出现模型无工具可用时把 QPS 凭空编造成 450；内置真实指标名速查表，
     *    禁止模型使用本系统不存在的指标名（如 http_requests_total）；
     *    输出自然语言而非 JSON（本 Bean 只服务交互问答，程序化解析只在巡检链路）。
     */
    @Bean
    public ChatClient opsAgentClient(OllamaChatModel ollamaChatModel,
                                     @Value("${aiops.models.fast}") String fastModel,
                                     PrometheusTool prometheusTool,
                                     SystemHealthTools systemHealthTools) {
        return ChatClient.builder(ollamaChatModel)
                .defaultOptions(OllamaChatOptions.builder()
                        .model(fastModel)
                        .disableThinking())
                .defaultTools(prometheusTool, systemHealthTools)
                .defaultSystem(ChatPrompts.OPS_AGENT_SYSTEM)
                .build();
    }

    // ------------------------------------------------------------------
    // 远程模型（智谱 BigModel，OpenAI 兼容协议）
    // 未配置 api-key 时下面两个 Bean 不装配，各通道保持纯本地 Ollama。
    // ------------------------------------------------------------------

    /**
     * 智谱 ChatModel：手工装配而非用 starter 自动装配。
     * <p>
     * Spring AI 2.0.3 的 OpenAI 模块已切到官方 {@code com.openai} SDK，
     * {@link OpenAiSetup} 负责把 baseUrl/apiKey/超时/重试装进同步 + 异步客户端；
     * 流式（{@code .stream()}）走异步客户端，所以两个都必须建，只建同步会在流式时 NPE。
     * <p>
     * {@code spring.ai.model.chat} 保持 {@code ollama}：自动装配只选 Ollama，
     * 智谱模型作为普通 Bean 并存，互不干扰。
     */
    @Bean
    @ConditionalOnExpression("'${aiops.models.zhipu.api-key:}' != ''")
    public OpenAiChatModel zhipuChatModel(ZhipuProperties props) {
        OpenAIClient sync = OpenAiSetup.setupSyncClient(
                props.getBaseUrl(), props.getApiKey(), null, null, null, null,
                false, false, props.getModel(), props.getTimeout(), props.getMaxRetries(),
                null, Map.of(), ObservationRegistry.NOOP, new SimpleMeterRegistry(), List.of());
        OpenAIClientAsync async = OpenAiSetup.setupAsyncClient(
                props.getBaseUrl(), props.getApiKey(), null, null, null, null,
                false, false, props.getModel(), props.getTimeout(), props.getMaxRetries(),
                null, Map.of(), ObservationRegistry.NOOP, new SimpleMeterRegistry(), List.of());
        return OpenAiChatModel.builder()
                .openAiClient(sync)
                .openAiClientAsync(async)
                .options(OpenAiChatOptions.builder().model(props.getModel()).build())
                .build();
    }

    /** 远程深度通道 ChatClient（仅配了 Key 才存在；Bean 名供网关按名查找） */
    @Bean
    @ConditionalOnExpression("'${aiops.models.zhipu.api-key:}' != ''")
    public ChatClient zhipuDeepChatClient(OpenAiChatModel zhipuChatModel) {
        return ChatClient.builder(zhipuChatModel).build();
    }

    /**
     * OPS 交互问答网关：远程 Function Calling 优先，本地 opsAgentClient 兜底。
     * 远程客户端与本地使用同一套工具（PrometheusTool + SystemHealthTools）与系统提示词；
     * 本地兜底关闭且远程全失败时明确报错，避免把请求打到不存在的本机模型。
     */
    @Bean
    public DeepChatGateway opsChatGateway(@Qualifier("opsAgentClient") ChatClient localOps,
                                          @Value("${aiops.models.fast}") String fastModel,
                                          @Value("${aiops.models.local-fallback-enabled:true}") boolean localFallbackEnabled,
                                          ZhipuProperties props,
                                          ObjectProvider<OpenAiChatModel> remoteModelProvider,
                                          PrometheusTool prometheusTool,
                                          SystemHealthTools systemHealthTools,
                                          MetricsService metricsService) {
        DeepChatGateway.FallbackListener listener =
                (from, to, reason) -> metricsService.recordModelFallback("ops", from, to, reason);
        DeepChatGateway.Backend local = localFallbackEnabled
                ? new DeepChatGateway.Backend("ollama", fastModel, localOps,
                        OllamaChatOptions.builder().model(fastModel).disableThinking())
                : null;
        OpenAiChatModel remoteModel = remoteModelProvider.getIfAvailable();
        if (!props.enabled() || remoteModel == null) {
            if (local == null) {
                throw new IllegalStateException("OPS 通道没有远程模型，且已关闭本地兜底：请配置 aiops.models.zhipu.api-key 或开启 local-fallback-enabled");
            }
            log.info("[AiConfig] OPS 通道 provider=ollama model={}（未配置远程 Key，纯本地工具调用）", fastModel);
            return new DeepChatGateway(local, List.of(), listener);
        }
        List<DeepChatGateway.Backend> remotes = new ArrayList<>();
        remotes.add(new DeepChatGateway.Backend("zhipu", props.getModel(),
                buildRemoteOpsClient(remoteModel, props.getModel(), prometheusTool, systemHealthTools),
                OpenAiChatOptions.builder().model(props.getModel())));
        String fallback = props.getFallbackModel();
        if (fallback != null && !fallback.isBlank() && !fallback.equals(props.getModel())) {
            remotes.add(new DeepChatGateway.Backend("zhipu", fallback,
                    buildRemoteOpsClient(remoteModel, fallback, prometheusTool, systemHealthTools),
                    OpenAiChatOptions.builder().model(fallback)));
        }
        log.info("[AiConfig] OPS 通道 provider=zhipu 工具调用链路={} → 本地 {}",
                remotes.stream().map(DeepChatGateway.Backend::model).toList(),
                local == null ? "已关闭" : fastModel);
        return new DeepChatGateway(local, remotes, listener);
    }

    private ChatClient buildRemoteOpsClient(OpenAiChatModel remoteModel, String modelName,
                                            PrometheusTool prometheusTool, SystemHealthTools systemHealthTools) {
        return ChatClient.builder(remoteModel)
                .defaultOptions(OpenAiChatOptions.builder().model(modelName))
                .defaultTools(prometheusTool, systemHealthTools)
                .defaultSystem(ChatPrompts.OPS_AGENT_SYSTEM)
                .build();
    }

    /**
     * 快速通道网关：远程优先、本地兜底。
     * <p>
     * 之前快速通道写死本地 qwen，导致“配了远程 Key 也只有深度请求走远程”：
     * 生产高可用环境里，聊天主路径仍然被单机 Ollama 卡住。现在快速通道与深度通道
     * 共用同一套远程降级链；本地是否作为兜底由 {@code aiops.models.local-fallback-enabled} 决定。
     */
    @Bean
    public DeepChatGateway fastChatGateway(@Qualifier("qwenChatClient") ChatClient localFast,
                                           @Value("${aiops.models.fast}") String fastModel,
                                           @Value("${aiops.models.local-fallback-enabled:true}") boolean localFallbackEnabled,
                                           ZhipuProperties props,
                                           Map<String, ChatClient> chatClients,
                                           MetricsService metricsService) {
        return buildFastGateway("fast", localFast, fastModel, localFallbackEnabled,
                props, chatClients, metricsService);
    }

    /** 构建快速/巡检共用的远程→本地网关链（关闭本地兜底且无远程时启动即失败，避免静默无模型可用）。 */
    private DeepChatGateway buildFastGateway(String channel,
                                             ChatClient localFast,
                                             String fastModel,
                                             boolean localFallbackEnabled,
                                             ZhipuProperties props,
                                             Map<String, ChatClient> chatClients,
                                             MetricsService metricsService) {
        DeepChatGateway.FallbackListener listener =
                (from, to, reason) -> metricsService.recordModelFallback(channel, from, to, reason);
        DeepChatGateway.Backend local = localFallbackEnabled
                ? new DeepChatGateway.Backend("ollama", fastModel, localFast,
                        OllamaChatOptions.builder().model(fastModel).disableThinking())
                : null;
        ChatClient remoteClient = chatClients.get("zhipuDeepChatClient");
        if (!props.enabled() || remoteClient == null) {
            if (local == null) {
                throw new IllegalStateException(channel + " 通道没有远程模型，且已关闭本地兜底：请配置 aiops.models.zhipu.api-key 或开启 local-fallback-enabled");
            }
            log.info("[AiConfig] {} 通道 provider=ollama model={}（未配置远程 Key，纯本地）", channel, fastModel);
            return new DeepChatGateway(local, List.of(), listener);
        }
        List<DeepChatGateway.Backend> remotes = new ArrayList<>();
        remotes.add(new DeepChatGateway.Backend("zhipu", props.getModel(), remoteClient,
                OpenAiChatOptions.builder().model(props.getModel())));
        String fallback = props.getFallbackModel();
        if (fallback != null && !fallback.isBlank() && !fallback.equals(props.getModel())) {
            remotes.add(new DeepChatGateway.Backend("zhipu", fallback, remoteClient,
                    OpenAiChatOptions.builder().model(fallback)));
        }
        log.info("[AiConfig] {} 通道 provider=zhipu 链路={} → 本地 {}",
                channel, remotes.stream().map(DeepChatGateway.Backend::model).toList(),
                local == null ? "已关闭" : fastModel);
        return new DeepChatGateway(local, remotes, listener);
    }

    /**
     * 深度通道网关：远程优先、本地兜底。RAG 问答、流式对话、深度诊断都从这里走，
     * 未配置远程时与改造前完全等价（直接打本地 deepseek-r1:8b）。
     */
    @Bean
    public DeepChatGateway deepChatGateway(@Qualifier("deepseekChatClient") ChatClient localDeep,
                                           @Value("${spring.ai.ollama.chat.model}") String localModel,
                                           @Value("${aiops.models.local-fallback-enabled:true}") boolean localFallbackEnabled,
                                           ZhipuProperties props,
                                           Map<String, ChatClient> chatClients,
                                           MetricsService metricsService) {
        DeepChatGateway.FallbackListener listener =
                (from, to, reason) -> metricsService.recordModelFallback("deep", from, to, reason);
        DeepChatGateway.Backend local = localFallbackEnabled
                ? new DeepChatGateway.Backend("ollama", localModel, localDeep,
                        OllamaChatOptions.builder().enableThinking())
                : null;
        ChatClient remoteClient = chatClients.get("zhipuDeepChatClient");
        if (!props.enabled() || remoteClient == null) {
            if (local == null) {
                throw new IllegalStateException("深度通道没有远程模型，且已关闭本地兜底：请配置 aiops.models.zhipu.api-key 或开启 local-fallback-enabled");
            }
            log.info("[AiConfig] 深度通道 provider=ollama model={}（未配置智谱 Key，纯本地）", localModel);
            return new DeepChatGateway(local, List.of(), listener);
        }
        List<DeepChatGateway.Backend> remotes = new ArrayList<>();
        remotes.add(new DeepChatGateway.Backend("zhipu", props.getModel(), remoteClient,
                OpenAiChatOptions.builder()
                        .model(props.getModel())
                        // 智谱思考开关：OpenAI 协议没有 thinking 字段，用 extraBody 原样透传
                        .extraBody(Map.of("thinking", Map.of("type", "enabled")))));
        String fallback = props.getFallbackModel();
        if (fallback != null && !fallback.isBlank() && !fallback.equals(props.getModel())) {
            // 降级模型不带 thinking：glm-4-flash-250414 不支持思考开关，
            // 多送一个它不认识的字段只会换来 400（降级档本来就是不要思考、要可用）
            remotes.add(new DeepChatGateway.Backend("zhipu", fallback, remoteClient,
                    OpenAiChatOptions.builder().model(fallback)));
        }
        log.info("[AiConfig] 深度通道 provider=zhipu 链路={} → 本地 {}",
                remotes.stream().map(DeepChatGateway.Backend::model).toList(),
                local == null ? "已关闭" : localModel);
        return new DeepChatGateway(local, remotes, listener);
    }
}
