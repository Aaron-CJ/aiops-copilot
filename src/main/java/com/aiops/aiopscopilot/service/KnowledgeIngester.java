package com.aiops.aiopscopilot.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.QueryResults;
import io.milvus.param.R;
import io.milvus.param.dml.QueryParam;
import io.milvus.response.QueryResultsWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.StreamUtils;

/**
 * 知识库初始化器：按 {@link #KNOWLEDGE_DOCUMENTS} 读取多份知识文件 → 文本切片（Text Chunking）
 * → Embedding 向量化 → 写入 Milvus。
 * <p>
 * <b>文档隔离</b>：每份文件写入时携带 {@code scope} 元数据。内部制度为
 * {@link KnowledgeScopes#INTERNAL}，页面使用指南为 {@link KnowledgeScopes#CUSTOMER_SERVICE}；
 * 智能客服检索时只查客服域，从数据层保证员工制度不会被客服通道召回。
 * <p>
 * <b>文档标题约定</b>：每份文件的首个非空行若写成「知识库：文档标题」，
 * 标题会被提取为每个片段的 source 元数据（RAG 回答末尾的"来源：xxx"即引用它），
 * 并从切片正文中剥离——避免同一份文档里"文件名"和"正文标题"两个来源候选
 * 导致模型在流式/非流式回答中引用不一致。首个非空行不符合该约定时，
 * source 兜底为文件名 knowledge.txt。
 * <p>
 * <b>原子更新（代次切换）</b>：每次 ingest 生成一个 {@code indexGeneration} 代次，
 * 每个切片携带该元数据。流程改为「先把新代次完整写入（含 embedding），成功后再清理旧代次」：
 * <ul>
 *   <li>embedding / 写入失败时旧索引原封不动，只尝试清掉本代半成品，知识库不会变空；</li>
 *   <li>写入成功后按 {@code indexGeneration != 本代} 清理上一个代次，再清理升级前没有代次标签的历史片段；</li>
 *   <li>清理阶段失败的代价只是新旧片段短暂并存（检索可能重复召回），重跑一次 ingest 即可收敛，
 *       不会丢失可用索引。</li>
 * </ul>
 * 并发检索在切换窗口内最多看到新旧两代并存，不会看到空库或半成品。
 */
@Service
public class KnowledgeIngester {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeIngester.class);

    /** 无标题文档的兜底来源名，也是历史单文件数据的旧 source 值 */
    private static final String FALLBACK_SOURCE = "knowledge.txt";

    /** 片段元数据里的代次键：同一次 ingest 写入的所有切片共享同一个值 */
    static final String GENERATION_KEY = "indexGeneration";

    /** 与 application.yml 的 spring.ai.vectorstore.milvus.collection-name 默认值保持一致 */
    private static final String DEFAULT_COLLECTION_NAME = "aiops_knowledge";

    /** 单次查询历史片段主键的上限（Milvus query 窗口上限 16384，远大于现有切片量） */
    private static final long LEGACY_QUERY_LIMIT = 16384L;

    /**
     * 查询「升级前写入、metadata 没有 {@code indexGeneration}」的历史片段主键。
     * <p>
     * Milvus 过滤语义里缺键的行不匹配 {@code !=} / {@code not in}（三值逻辑），只有
     * {@code is null} 能命中缺键行；而 Spring AI 的过滤表达式解析器不支持 {@code is null}，
     * 所以这条清理走原生客户端。条件限定在本 ingester 负责的两个知识域与历史兜底 source，
     * 不波及同一 collection 里其他域（如个人知识）的向量。
     */
    static final String LEGACY_QUERY_EXPR = "metadata[\"" + GENERATION_KEY + "\"] is null and (metadata[\"scope\"] in [\""
            + KnowledgeScopes.INTERNAL + "\", \"" + KnowledgeScopes.CUSTOMER_SERVICE + "\"] or metadata[\"source\"] == \""
            + FALLBACK_SOURCE + "\")";

    /** 知识文件与所属域：新增内置文档时在此登记，scope 决定哪些通道可以检索到它 */
    private static final List<BuiltInDocument> KNOWLEDGE_DOCUMENTS = List.of(
            new BuiltInDocument("knowledge/internal.txt", KnowledgeScopes.INTERNAL),
            new BuiltInDocument("knowledge/customer-service.txt", KnowledgeScopes.CUSTOMER_SERVICE));

    /** 标题行正则：捕获「知识库：」之后的标题文本（冒号兼容中文：与英文:） */
    private static final Pattern TITLE_LINE = Pattern.compile("^知识库[：:]\\s*(.+)\\s*$");

    private final VectorStore vectorStore;
    private final KnowledgeDocumentStore documentStore;
    private final TokenTextSplitter textSplitter;
    private final String collectionName;

    public KnowledgeIngester(VectorStore vectorStore, KnowledgeDocumentStore documentStore) {
        this(vectorStore, documentStore, DEFAULT_COLLECTION_NAME);
    }

    @Autowired
    public KnowledgeIngester(VectorStore vectorStore, KnowledgeDocumentStore documentStore,
            @Value("${spring.ai.vectorstore.milvus.collection-name:" + DEFAULT_COLLECTION_NAME + "}") String collectionName) {
        this.vectorStore = vectorStore;
        this.documentStore = documentStore;
        this.collectionName = collectionName.isBlank() ? DEFAULT_COLLECTION_NAME : collectionName;
        // 基于 Token 的文本切片器：400 token/片段，比默认 800 更细粒度，语义检索更精准
        // 注：Spring AI 2.0 的 Builder API 未提供 chunkOverlap 配置项
        this.textSplitter = TokenTextSplitter.builder()
                .withChunkSize(400)
                .build();
    }

    /**
     * 执行一次全量知识摄入（标题约定与原子更新语义见类注释），重复调用幂等。
     * <p>
     * 加 synchronized：两个并发 ingest 会交错写入多个代次，旧代次清理可能误删对方刚写入的片段。
     * 摄入是低频运维操作，方法级锁即可，无需更细的并发控制。
     *
     * @return 实际写入 Milvus 的文本片段数量
     * @throws IOException 知识文件读取失败，或标题含引号（无法安全构建 Milvus 过滤表达式）
     */
    public synchronized int ingest() throws IOException {
        // 先读取全部资料（内置 + 用户自建）并切片；读取/切片失败时不动任何旧向量。
        List<IngestSource> sourcesToIngest = new ArrayList<>();
        for (BuiltInDocument doc : KNOWLEDGE_DOCUMENTS) {
            ResolvedSource resolved = readAndResolve(doc.resource());
            sourcesToIngest.add(new IngestSource(resolved.source(), resolved.content(), doc.scope()));
        }
        for (KnowledgeDocumentStore.CustomDocument custom : documentStore.all()) {
            if (custom.title().contains("'") || custom.title().contains("\"")) {
                throw new IOException("知识库资料标题含英文引号，无法安全构建 Milvus 过滤表达式: " + custom.title());
            }
            sourcesToIngest.add(new IngestSource(custom.title(), custom.content(), custom.scope()));
        }

        String generation = UUID.randomUUID().toString();
        List<Document> allChunks = new ArrayList<>();
        for (IngestSource source : sourcesToIngest) {
            if (source.content().isBlank()) {
                continue;
            }
            // 切片继承 source、scope 与本次代次，检索时按 scope 隔离知识域，更新时按代次切换
            Document document = new Document(source.content(),
                    Map.of("source", source.source(), "scope", source.scope(), GENERATION_KEY, generation));
            allChunks.addAll(textSplitter.apply(List.of(document)));
        }

        // 1) 先把新代次完整写入（embedding 也在 add 内完成）。
        //    失败时旧代次原封不动，只尝试清掉本次可能写入的半成品，避免知识库被清空。
        try {
            vectorStore.add(allChunks);
        } catch (RuntimeException addFailure) {
            try {
                vectorStore.delete(GENERATION_KEY + " == '" + generation + "'");
            } catch (RuntimeException cleanupFailure) {
                addFailure.addSuppressed(cleanupFailure);
            }
            throw addFailure;
        }

        // 2) 新代次写入成功后再替换旧代次：标题改名、删除资料、改 scope 留下的旧片段
        //    都在这一步统一清掉（旧代次带 indexGeneration，可用 != 过滤）。
        vectorStore.delete(GENERATION_KEY + " != '" + generation + "'");

        // 3) 升级前写入的历史片段没有 indexGeneration，!= 匹配不到，需按原生查询单独清理。
        deleteLegacyUntaggedChunks();

        return allChunks.size();
    }

    /**
     * 清理升级前写入、metadata 没有 {@link #GENERATION_KEY} 的历史片段（仅限本 ingester 负责的知识域）。
     * <p>
     * 向量库实现不提供原生客户端（例如单测 mock）时跳过：新代次已写入，旧片段只是暂时重复，不影响可用性。
     */
    private void deleteLegacyUntaggedChunks() {
        Optional<MilvusServiceClient> nativeClient = vectorStore.getNativeClient();
        if (nativeClient.isEmpty()) {
            log.debug("[KnowledgeIngester] 向量库未提供原生客户端，跳过历史无代次片段清理");
            return;
        }
        MilvusServiceClient client = nativeClient.get();
        QueryParam query = QueryParam.newBuilder()
                .withCollectionName(collectionName)
                .withExpr(LEGACY_QUERY_EXPR)
                .withOutFields(List.of("doc_id"))
                .withLimit(LEGACY_QUERY_LIMIT)
                .build();
        R<QueryResults> response = client.query(query);
        if (response == null || response.getStatus() == null
                || response.getStatus() != R.Status.Success.getCode() || response.getData() == null) {
            String reason = response == null ? "响应为空" : response.getMessage();
            throw new IllegalStateException("查询历史知识片段失败：" + reason);
        }
        List<String> legacyIds = new QueryResultsWrapper(response.getData()).getRowRecords().stream()
                .map(row -> row.get("doc_id"))
                .filter(Objects::nonNull)
                .map(Object::toString)
                .filter(id -> !id.isBlank())
                .toList();
        if (legacyIds.isEmpty()) {
            return;
        }
        vectorStore.delete(legacyIds);
        log.info("[KnowledgeIngester] 已清理 {} 条升级前无代次标记的历史知识片段", legacyIds.size());
    }

    private static ResolvedSource readAndResolve(String resourcePath) throws IOException {
        Resource resource = new ClassPathResource(resourcePath);
        String rawContent;
        // StreamUtils.copyToString 不会关闭流，必须 try-with-resources，否则每次摄入泄漏一个文件句柄
        try (InputStream in = resource.getInputStream()) {
            rawContent = StreamUtils.copyToString(in, StandardCharsets.UTF_8);
        }
        return resolveSourceAndBody(rawContent);
    }

    /** 内置知识文件及其所属域：scope 会写入每个片段的元数据 */
    private record BuiltInDocument(String resource, String scope) {
    }

    /** 一次摄入的资料来源（内置或用户自建） */
    private record IngestSource(String source, String content, String scope) {
    }

    /** 标题提取结果：source 为来源名（无标题文档兜底文件名），content 为剥离标题行后的正文 */
    record ResolvedSource(String source, String content) {
    }

    /**
     * 标题提取状态机（纯函数，便于单测全部分支）：
     * 只检查"首个非空行"——命中「知识库：标题」约定则提取为 source 并从正文剥离，
     * 首个非空行不是标题则认定整篇无标题，正文中再出现"知识库："也不误判。
     *
     * @throws IOException 标题含引号（" 或 '）——source 会拼进 Milvus 删除表达式的
     *                     字符串字面量，含引号会破坏表达式，拒绝而不是静默转义
     */
    static ResolvedSource resolveSourceAndBody(String rawContent) throws IOException {
        String source = FALLBACK_SOURCE;
        StringBuilder body = new StringBuilder();
        boolean titleResolved = false;
        for (String line : rawContent.split("\\R", -1)) {
            if (!titleResolved) {
                Matcher matcher = TITLE_LINE.matcher(line);
                if (matcher.matches()) {
                    String title = matcher.group(1).trim();
                    if (title.contains("'") || title.contains("\"")) {
                        throw new IOException("知识库标题含引号（\" 或 '），无法安全构建 Milvus 过滤表达式，请修改标题: " + title);
                    }
                    source = title;
                    titleResolved = true;
                    continue;
                }
                if (!line.isBlank()) {
                    // 首个非空行不是标题：认定文档无标题，关闭匹配；该行是正文，下面照常追加
                    titleResolved = true;
                }
                // 标题之前的空行：开关保持 false，继续向下寻找首个非空行
            }
            body.append(line).append('\n');
        }
        // 标题行被抽走后文首可能残留空行，统一 strip 掉
        return new ResolvedSource(source, body.toString().strip());
    }
}
