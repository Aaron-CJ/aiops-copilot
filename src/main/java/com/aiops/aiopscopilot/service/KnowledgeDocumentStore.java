package com.aiops.aiopscopilot.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.aiops.aiopscopilot.common.exception.BusinessException;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 单用户知识库资料仓库：保存用户自己添加或上传的文本资料，落盘到
 * {@code aiops.knowledge.dir}（默认 {@code data/knowledge-docs}），不依赖数据库。
 * <p>
 * 只存原文与分类；切片和向量化在 {@link KnowledgeIngester} 里统一完成。
 * 写入采用临时文件 + 原子替换，保存失败不会留下半截 JSON。
 */
@NullMarked
@Component
public class KnowledgeDocumentStore {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeDocumentStore.class);
    private static final String FILE_NAME = "documents.json";
    static final int MAX_TITLE_CHARS = 80;
    static final int MAX_CONTENT_CHARS = 100_000;
    static final int MAX_DOCUMENTS = 50;
    static final int MAX_TOTAL_CHARS = 500_000;
    private static final int PREVIEW_CHARS = 140;

    private final ObjectMapper mapper = new ObjectMapper();
    private final Path dir;

    @Autowired
    public KnowledgeDocumentStore(@Value("${aiops.knowledge.dir:data/knowledge-docs}") String dir) {
        this(Path.of(dir.isBlank() ? "data/knowledge-docs" : dir).toAbsolutePath());
    }

    KnowledgeDocumentStore(Path dir) {
        this.dir = dir;
    }

    /** 返回全部知识资料（最新添加的在前），列表不带正文，只带短预览 */
    public synchronized List<DocumentSummary> list() {
        List<CustomDocument> docs = new ArrayList<>(load());
        Collections.reverse(docs);
        return docs.stream().map(KnowledgeDocumentStore::summarize).toList();
    }

    /** 供知识库摄入使用：读取完整原文 */
    public synchronized List<CustomDocument> all() {
        return List.copyOf(load());
    }

    public synchronized CustomDocument create(@Nullable String rawTitle,
                                              @Nullable String rawContent,
                                              @Nullable String rawScope) {
        String title = normalizeTitle(rawTitle);
        String content = normalizeContent(rawContent);
        String scope = normalizeScope(rawScope);
        List<CustomDocument> docs = new ArrayList<>(load());
        if (docs.stream().anyMatch(doc -> doc.title().equalsIgnoreCase(title))) {
            throw new BusinessException(400, "已经有同名资料了，请换一个标题");
        }
        if (docs.size() >= MAX_DOCUMENTS) {
            throw new BusinessException(400, "知识库资料最多保存 " + MAX_DOCUMENTS + " 份，请先删除不用的资料");
        }
        int totalChars = docs.stream().mapToInt(doc -> doc.content().length()).sum();
        if (totalChars + content.length() > MAX_TOTAL_CHARS) {
            throw new BusinessException(400, "知识库资料总字数不能超过 " + MAX_TOTAL_CHARS + " 字，请先删除不用的资料");
        }
        Instant now = Instant.now();
        CustomDocument created = new CustomDocument(
                UUID.randomUUID().toString(), title, scope, content, now.toString(), now.toString());
        docs.add(created);
        save(docs);
        return created;
    }

    /** @return 是否真的删掉了一份资料 */
    public synchronized boolean delete(String id) {
        List<CustomDocument> docs = new ArrayList<>(load());
        boolean removed = docs.removeIf(doc -> doc.id().equals(id));
        if (removed) {
            save(docs);
        }
        return removed;
    }

    public static DocumentSummary summarize(CustomDocument doc) {
        String compact = doc.content().replaceAll("\\s+", " ").strip();
        String preview = compact.length() <= PREVIEW_CHARS
                ? compact
                : compact.substring(0, PREVIEW_CHARS) + "…";
        return new DocumentSummary(doc.id(), doc.title(), doc.scope(), doc.content().length(),
                preview, doc.createdAt(), doc.updatedAt());
    }

    private static String normalizeTitle(@Nullable String raw) {
        String title = raw == null ? "" : raw.replaceAll("\\s+", " ").strip();
        if (title.isEmpty()) {
            throw new BusinessException(400, "请填写资料标题");
        }
        if (title.length() > MAX_TITLE_CHARS) {
            throw new BusinessException(400, "资料标题不能超过 " + MAX_TITLE_CHARS + " 个字");
        }
        if (title.contains("'") || title.contains("\"")) {
            throw new BusinessException(400, "资料标题不能包含英文单引号或双引号");
        }
        return title;
    }

    private static String normalizeContent(@Nullable String raw) {
        String content = raw == null ? "" : raw.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (content.isEmpty()) {
            throw new BusinessException(400, "资料内容不能为空");
        }
        if (content.length() > MAX_CONTENT_CHARS) {
            throw new BusinessException(400, "单份资料不能超过 " + MAX_CONTENT_CHARS + " 字，请拆分后再添加");
        }
        return content;
    }

    private static String normalizeScope(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return KnowledgeScopes.INTERNAL;
        }
        String scope = raw.strip();
        if (!KnowledgeScopes.INTERNAL.equals(scope) && !KnowledgeScopes.CUSTOMER_SERVICE.equals(scope)) {
            throw new BusinessException(400, "资料适用范围只能是“仅知识库问答”或“知识库问答 + 智能客服”");
        }
        return scope;
    }

    private List<CustomDocument> load() {
        Path file = dir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return new ArrayList<>();
        }
        List<CustomDocument> stored;
        try {
            stored = mapper.readValue(
                    Files.readString(file), new TypeReference<List<CustomDocument>>() {});
        } catch (IOException | RuntimeException e) {
            log.warn("[KnowledgeDocumentStore] 读取知识资料失败：{}", e.toString(), e);
            throw new BusinessException(500, "知识资料读取失败，请检查资料文件是否损坏后重试");
        }
        if (stored == null) {
            log.warn("[KnowledgeDocumentStore] 知识资料文件内容为空值，拒绝按空列表覆盖");
            throw new BusinessException(500, "知识资料读取失败，请检查资料文件是否损坏后重试");
        }
        List<CustomDocument> out = new ArrayList<>();
        for (CustomDocument doc : stored) {
            boolean valid = doc != null && doc.id() != null && !doc.id().isBlank()
                    && doc.title() != null && doc.content() != null && !doc.content().isBlank()
                    && doc.scope() != null && doc.createdAt() != null
                    && (KnowledgeScopes.INTERNAL.equals(doc.scope())
                        || KnowledgeScopes.CUSTOMER_SERVICE.equals(doc.scope()));
            if (!valid) {
                log.warn("[KnowledgeDocumentStore] 知识资料文件存在无效记录，拒绝按空列表覆盖");
                throw new BusinessException(500, "知识资料文件内容异常，请修复或恢复备份后重试");
            }
            out.add(doc);
        }
        return out;
    }

    private void save(List<CustomDocument> docs) {
        Path target = dir.resolve(FILE_NAME);
        Path temp = dir.resolve(FILE_NAME + ".tmp");
        try {
            Files.createDirectories(dir);
            mapper.writeValue(temp.toFile(), docs);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 清理临时文件失败不掩盖原始保存异常
            }
            log.warn("[KnowledgeDocumentStore] 保存知识资料失败：{}", e.toString());
            throw new BusinessException(500, "资料保存失败，请稍后重试");
        }
    }

    /** 一份用户自建资料：正文单独保存，列表接口只返回摘要 */
    public record CustomDocument(String id, String title, String scope, String content,
                                 String createdAt, String updatedAt) {
    }

    /** 列表展示用摘要 */
    public record DocumentSummary(String id, String title, String scope, int charCount,
                                  String preview, String createdAt, String updatedAt) {
    }
}