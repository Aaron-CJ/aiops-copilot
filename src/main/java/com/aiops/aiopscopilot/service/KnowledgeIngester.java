package com.aiops.aiopscopilot.service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.ai.vectorstore.VectorStore;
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
 */
@Service
public class KnowledgeIngester {

    /** 无标题文档的兜底来源名，也是历史单文件数据的旧 source 值 */
    private static final String FALLBACK_SOURCE = "knowledge.txt";

    /** 知识文件与所属域：新增内置文档时在此登记，scope 决定哪些通道可以检索到它 */
    private static final List<BuiltInDocument> KNOWLEDGE_DOCUMENTS = List.of(
            new BuiltInDocument("knowledge/internal.txt", KnowledgeScopes.INTERNAL),
            new BuiltInDocument("knowledge/customer-service.txt", KnowledgeScopes.CUSTOMER_SERVICE));

    /** 标题行正则：捕获「知识库：」之后的标题文本（冒号兼容中文：与英文:） */
    private static final Pattern TITLE_LINE = Pattern.compile("^知识库[：:]\\s*(.+)\\s*$");

    private final VectorStore vectorStore;
    private final KnowledgeDocumentStore documentStore;
    private final TokenTextSplitter textSplitter;

    public KnowledgeIngester(VectorStore vectorStore, KnowledgeDocumentStore documentStore) {
        this.vectorStore = vectorStore;
        this.documentStore = documentStore;
        // 基于 Token 的文本切片器：400 token/片段，比默认 800 更细粒度，语义检索更精准
        // 注：Spring AI 2.0 的 Builder API 未提供 chunkOverlap 配置项
        this.textSplitter = TokenTextSplitter.builder()
                .withChunkSize(400)
                .build();
    }

    /**
     * 执行一次全量知识摄入（标题约定见类注释），重复调用幂等。
     * <p>
     * 加 synchronized：两个并发 ingest 会交错执行 delete→add，可能写入两份重复片段
     * （期间检索会重复召回）。摄入是低频运维操作，方法级锁即可，无需更细的并发控制。
     *
     * @return 实际写入 Milvus 的文本片段数量
     * @throws IOException 知识文件读取失败，或标题含引号（无法安全构建 Milvus 过滤表达式）
     */
    public synchronized int ingest() throws IOException {
        // 先读取全部资料（内置 + 用户自建），读取失败时不要先删旧向量，避免把现有知识库清空。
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

        Set<String> sources = new LinkedHashSet<>();
        Set<String> scopes = new LinkedHashSet<>();
        List<Document> allChunks = new ArrayList<>();
        for (IngestSource source : sourcesToIngest) {
            if (source.content().isBlank()) {
                continue;
            }
            sources.add(source.source());
            scopes.add(source.scope());
            // 切片继承 source 与 scope，检索时按 scope 隔离知识域
            Document document = new Document(source.content(),
                    Map.of("source", source.source(), "scope", source.scope()));
            allChunks.addAll(textSplitter.apply(List.of(document)));
        }

        // 防重删除：先删同名旧片段，重复 ingest 保持幂等
        for (String source : sources) {
            vectorStore.delete("source == '" + source + "'");
        }

        // 标题改名、删除资料后旧 source 已不在 sources 中，仅按 source 删除会留下孤儿片段并重复召回。
        // 每个文档域只由本 ingester 写入，按 scope 全量清理是安全且完整的（add 在删除之后）。
        scopes.add(KnowledgeScopes.INTERNAL);
        scopes.add(KnowledgeScopes.CUSTOMER_SERVICE);
        for (String scope : scopes) {
            vectorStore.delete("scope == '" + scope + "'");
        }

        // 标题方案上线前灌入的历史片段 source 是文件名 knowledge.txt（可能没有 scope）；
        // 若当前文档没有使用这个来源名，再补删一次，避免新旧数据并存导致重复召回。
        if (!sources.contains(FALLBACK_SOURCE)) {
            vectorStore.delete("source == '" + FALLBACK_SOURCE + "'");
        }

        vectorStore.add(allChunks);
        return allChunks.size();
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
