package com.aiops.aiopscopilot.controller;

import java.io.IOException;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.aiops.aiopscopilot.common.result.Result;
import com.aiops.aiopscopilot.service.KnowledgeIngester;

/**
 * 知识库管理接口，挂在 /api/ai 下：
 * <ul>
 *   <li>{@code POST /ingest} — 重新灌入知识库（切片→bge-m3 向量化→写 Milvus；
 *       写副作用操作用 POST，不挂在 GET 上）</li>
 * </ul>
 * 问答能力统一由会话型入口 {@code /api/chat} 提供（自由对话 / RAG / 运维问答 / 智能客服）。
 */
@RestController
@RequestMapping("/api/ai")
public class AiChatController {

    private final KnowledgeIngester knowledgeIngester;

    public AiChatController(KnowledgeIngester knowledgeIngester) {
        this.knowledgeIngester = knowledgeIngester;
    }

    /**
     * 知识库初始化接口（POST——写 Milvus 的副作用操作）：需先启动 Milvus 并本地拉取
     * embedding 模型（ollama pull bge-m3）。
     *
     * @return 写入 Milvus 的文本片段数量
     */
    @PostMapping("/ingest")
    public Result<Integer> ingest() throws IOException {
        int count = knowledgeIngester.ingest();
        return Result.success(count);
    }
}