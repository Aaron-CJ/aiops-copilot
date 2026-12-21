package com.aiops.aiopscopilot.service;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RAG 检索的边界契约。
 * <p>
 * 覆盖四条关键路径：上下文硬上限（防 Ollama 静默截断连 system 一起丢）、
 * 无命中走"未找到"分支（省一次模型调用）、候选文本全空白等同未命中
 * （避免拿空上下文发起一次必然空答的调用）、命中路径的来源去重与指标口径
 * （chunks 记录实际拼入上下文的片段数，而非候选数）。
 */
class KnowledgeRetrieverTest {

    @Test
    void contextIsCappedBeforeItReachesTheModel() {
        VectorStore store = mock(VectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(new Document("x".repeat(20_000))));

        KnowledgeRetriever retriever = new KnowledgeRetriever(
                store, new MetricsService(new SimpleMeterRegistry()));
        KnowledgeRetriever.Retrieval retrieval = retriever.retrieve("问题");

        assertTrue(retrieval.text().length() <= 6000,
                "RAG 上下文必须被截断到硬上限内，实际长度=" + retrieval.text().length());
    }

    @Test
    void noCandidatesYieldMissWithoutModelCall() {
        VectorStore store = mock(VectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        KnowledgeRetriever retriever = new KnowledgeRetriever(store, new MetricsService(registry));

        assertNull(retriever.retrieve("问题"), "无命中必须返回 null，让调用方走'未找到'分支");

        assertEquals(1.0, registry.get("aiops_rag_retrieval_total")
                .tag("result", "miss").counter().count(), "未命中必须如实记 miss 指标");
    }

    @Test
    void blankTextCandidatesAreTreatedAsMiss() {
        // 候选非空但文本全空白：等同未命中，不允许拿空上下文去调模型
        VectorStore store = mock(VectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(new Document("   "), new Document("")));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        KnowledgeRetriever retriever = new KnowledgeRetriever(store, new MetricsService(registry));

        assertNull(retriever.retrieve("问题"));

        assertEquals(1.0, registry.get("aiops_rag_retrieval_total")
                .tag("result", "miss").counter().count());
    }

    @Test
    void hitKeepsDistinctSourcesInOrderAndCountsRetainedChunks() {
        Document hitA = Document.builder()
                .text("alpha 段落内容").metadata(Map.of("source", "文档A")).build();
        Document hitB = Document.builder()
                .text("beta 段落内容").metadata(Map.of("source", "文档B")).build();
        Document blank = Document.builder()
                .text("   ").metadata(Map.of("source", "文档C")).build();
        VectorStore store = mock(VectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class)))
                .thenReturn(List.of(hitA, hitB, blank));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        KnowledgeRetriever retriever = new KnowledgeRetriever(store, new MetricsService(registry));

        KnowledgeRetriever.Retrieval retrieval = retriever.retrieve("问题");

        assertNotNull(retrieval);
        assertEquals(List.of("文档A", "文档B"), retrieval.sources(), "来源去重保序，空白候选不产生来源");
        assertTrue(retrieval.text().contains("【来源: 文档A】"), "每个片段必须携带来源标注");
        assertTrue(retrieval.text().contains("beta 段落内容"));
        assertEquals(2.0, registry.get("aiops_rag_retrieval_chunks").summary().totalAmount(),
                "chunks 指标记录实际拼入上下文的片段数（2），而非候选数（3）");
        assertEquals(1.0, registry.get("aiops_rag_retrieval_total")
                .tag("result", "hit").counter().count());
    }

    @Test
    void scopedRetrievalPushesScopeFilterIntoVectorSearch() {
        VectorStore store = mock(VectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        KnowledgeRetriever retriever = new KnowledgeRetriever(
                store, new MetricsService(new SimpleMeterRegistry()));

        retriever.retrieve("问题", KnowledgeScopes.CUSTOMER_SERVICE);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(store).similaritySearch(captor.capture());
        assertNotNull(captor.getValue().getFilterExpression(), "客服检索必须携带知识域过滤");
        assertTrue(captor.getValue().getFilterExpression().toString().contains("cs"),
                "过滤条件必须是客服域: " + captor.getValue().getFilterExpression());
    }

    @Test
    void unscopedRetrievalStaysFullLibrary() {
        VectorStore store = mock(VectorStore.class);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        KnowledgeRetriever retriever = new KnowledgeRetriever(
                store, new MetricsService(new SimpleMeterRegistry()));

        retriever.retrieve("问题");

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(store).similaritySearch(captor.capture());
        assertNull(captor.getValue().getFilterExpression(), "内部问答不传 scope 时必须检索全库");
    }

    @Test
    void ragUserPromptKeepsContextBeforeQuestion() {
        String prompt = KnowledgeRetriever.ragUserPrompt("知识内容", "用户问题");

        assertTrue(prompt.startsWith("知识库内容："));
        assertTrue(prompt.endsWith("用户问题"), "本轮问题必须拼在上下文之后");
    }
}
