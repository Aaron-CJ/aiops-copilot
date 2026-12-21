package com.aiops.aiopscopilot.controller;

import java.io.IOException;
import java.util.List;

import org.jspecify.annotations.NullMarked;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.aiops.aiopscopilot.common.audit.AuditLogger;
import com.aiops.aiopscopilot.common.exception.BusinessException;
import com.aiops.aiopscopilot.common.result.Result;
import com.aiops.aiopscopilot.service.KnowledgeDocumentStore;
import com.aiops.aiopscopilot.service.KnowledgeDocumentStore.CustomDocument;
import com.aiops.aiopscopilot.service.KnowledgeDocumentStore.DocumentSummary;
import com.aiops.aiopscopilot.service.KnowledgeTextExtractor;

/**
 * 知识库资料管理接口：单用户模式下由用户在系统设置里自行添加、上传、删除资料。
 * <p>
 * 资料本身先落到 {@link KnowledgeDocumentStore}；需要重新切片和写入向量库时，
 * 再调用 {@code POST /api/ai/ingest}（对应界面上的“更新知识库”按钮）。
 */
@RestController
@RequestMapping("/api/ai/knowledge")
@NullMarked
public class KnowledgeDocumentController {

    private final KnowledgeDocumentStore documentStore;
    private final KnowledgeTextExtractor textExtractor;
    private final AuditLogger auditLogger;

    public KnowledgeDocumentController(KnowledgeDocumentStore documentStore,
                                       KnowledgeTextExtractor textExtractor,
                                       AuditLogger auditLogger) {
        this.documentStore = documentStore;
        this.textExtractor = textExtractor;
        this.auditLogger = auditLogger;
    }

    @GetMapping("/documents")
    public Result<List<DocumentSummary>> list() {
        return Result.success(documentStore.list());
    }

    @PostMapping("/documents")
    public Result<DocumentSummary> create(@RequestBody CreateDocumentRequest request) {
        CustomDocument created = documentStore.create(request.title(), request.content(), request.scope());
        auditLogger.configChanged("knowledge-doc", "create", created.id(), created.title());
        return Result.success(KnowledgeDocumentStore.summarize(created));
    }

    @PostMapping(value = "/documents/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<DocumentSummary> upload(@RequestParam("file") MultipartFile file,
                                          @RequestParam(value = "title", required = false) String title,
                                          @RequestParam(value = "scope", required = false) String scope) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(400, "请选择要上传的资料文件");
        }
        String originalName = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().strip();
        String content;
        try {
            content = textExtractor.extract(originalName, file.getBytes());
        } catch (IOException e) {
            throw new BusinessException(500, "文件读取失败，请重试");
        }
        String resolvedTitle = title == null || title.isBlank() ? stripExtension(originalName) : title;
        CustomDocument created = documentStore.create(resolvedTitle, content, scope);
        auditLogger.configChanged("knowledge-doc", "upload", created.id(), created.title());
        return Result.success(KnowledgeDocumentStore.summarize(created));
    }

    @DeleteMapping("/documents/{id}")
    public Result<Void> delete(@PathVariable("id") String id) {
        if (!documentStore.delete(id)) {
            throw new BusinessException(404, "这份资料不存在或已经被删除");
        }
        auditLogger.configChanged("knowledge-doc", "delete", id, "deleted");
        return Result.success();
    }

    private static String stripExtension(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(0, dot) : filename;
    }

    /** 粘贴文字新增资料时的请求体 */
    public record CreateDocumentRequest(String title, String content, String scope) {
    }
}