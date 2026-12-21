package com.aiops.aiopscopilot.service;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.DataType;
import io.milvus.grpc.FieldData;
import io.milvus.grpc.QueryResults;
import io.milvus.grpc.ScalarField;
import io.milvus.grpc.StringArray;
import io.milvus.param.R;
import io.milvus.param.dml.QueryParam;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * KnowledgeIngester 测试：
 * <ul>
 *   <li>{@code resolveSourceAndBody} 是包级私有纯函数，同包测试直接调用，
 *       覆盖标题提取状态机的全部分支（含引号拒绝——source 会拼进 Milvus 表达式字面量，
 *       含引号会破坏表达式，生产代码选择抛异常而非静默转义）；</li>
 *   <li>{@code ingest()} 用 Mockito mock VectorStore 跑一遍真实 classpath 知识文件，
 *       验证"先写新代次、成功后再清旧代次；add 失败只清本代半成品"的原子更新接线，
 *       以及 source/scope/代次元数据与知识域隔离。切片器是本地 JTokkit，不依赖任何服务。</li>
 * </ul>
 */
class KnowledgeIngesterTest {

    @TempDir
    Path tempDir;

    // ==================== resolveSourceAndBody 纯函数分支 ====================

    /** 标准标题行：提取为 source，并从正文中剥离 */
    @Test
    void titleLineExtractedAsSourceAndStrippedFromBody() throws IOException {
        KnowledgeIngester.ResolvedSource r =
                KnowledgeIngester.resolveSourceAndBody("知识库：运维手册\n\n正文第一条\n正文第二条");

        assertEquals("运维手册", r.source());
        assertEquals("正文第一条\n正文第二条", r.content(), "标题行与文首空行应被剥离");
        assertFalse(r.content().contains("知识库："), "标题行不得残留在切片正文里");
    }

    /** 无标题文档：source 兜底为文件名，正文原样保留 */
    @Test
    void noTitleFallsBackToFileName() throws IOException {
        KnowledgeIngester.ResolvedSource r =
                KnowledgeIngester.resolveSourceAndBody("正文第一行\n知识库：这行在正文里，不是标题");

        assertEquals("knowledge.txt", r.source());
        assertTrue(r.content().startsWith("正文第一行"));
        assertTrue(r.content().contains("知识库：这行在正文里，不是标题"),
                "首个非空行不是标题后，正文中再出现的约定文本不得被误判为标题");
    }

    /** 标题前允许有任意空行：跳过空行继续找首个非空行 */
    @Test
    void leadingBlankLinesThenTitleStillExtracted() throws IOException {
        KnowledgeIngester.ResolvedSource r =
                KnowledgeIngester.resolveSourceAndBody("\n\n  \n知识库：X手册\n正文");

        assertEquals("X手册", r.source());
        assertEquals("正文", r.content());
    }

    /** 英文冒号 + 标题首尾空白：冒号兼容 :，标题做 trim */
    @Test
    void englishColonAndSurroundingSpacesAreTrimmed() throws IOException {
        KnowledgeIngester.ResolvedSource r =
                KnowledgeIngester.resolveSourceAndBody("知识库:   运维手册 V2   \n正文");

        assertEquals("运维手册 V2", r.source());
        assertEquals("正文", r.content());
    }

    /** 单引号标题：抛 IOException（引号会截断 Milvus 过滤表达式的字符串字面量） */
    @Test
    void singleQuoteInTitleRejected() {
        IOException ex = assertThrows(IOException.class,
                () -> KnowledgeIngester.resolveSourceAndBody("知识库：坏'标题\n正文"));
        assertTrue(ex.getMessage().contains("引号"), "异常信息应指向引号问题: " + ex.getMessage());
    }

    /** 双引号标题：同样拒绝 */
    @Test
    void doubleQuoteInTitleRejected() {
        assertThrows(IOException.class,
                () -> KnowledgeIngester.resolveSourceAndBody("知识库：坏\"标题\n正文"));
    }

    /** 空内容（极端输入）：兜底 source，不抛异常 */
    @Test
    void emptyContentYieldsFileNameSource() throws IOException {
        KnowledgeIngester.ResolvedSource r = KnowledgeIngester.resolveSourceAndBody("");

        assertEquals("knowledge.txt", r.source());
        assertEquals("", r.content());
    }

    // ==================== ingest() 接线（mock VectorStore + 真实 classpath 文件） ====================

    /**
     * 原子更新主流程：先 add 写入全新代次的切片，成功后才按代次清理旧向量；
     * 不再执行旧的"按 source/scope 清空再写入"。
     */
    @Test
    @SuppressWarnings("unchecked")
    void ingestWritesNewGenerationBeforeReplacingOldVectors() throws IOException {
        VectorStore vectorStore = mock(VectorStore.class);
        KnowledgeIngester ingester = new KnowledgeIngester(vectorStore, new KnowledgeDocumentStore(tempDir));

        int chunks = ingester.ingest();

        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(1)).add(captor.capture());
        List<Document> added = captor.getValue();
        assertEquals(chunks, added.size(), "返回值应等于实际写入切片数");
        assertFalse(added.isEmpty(), "语料至少应切出 1 个片段");

        // 同一批切片共享同一个非空代次
        Set<Object> generations = added.stream()
                .map(d -> d.getMetadata().get(KnowledgeIngester.GENERATION_KEY))
                .collect(Collectors.toSet());
        assertEquals(1, generations.size(), "同一次 ingest 的所有切片必须共享同一代次");
        Object generation = generations.iterator().next();
        assertTrue(generation instanceof String && !((String) generation).isBlank(), "代次应是非空字符串");

        // 写入成功后才清理非本代向量；旧的按 source/scope 清空在 add 之前执行会清空索引，已移除
        InOrder order = inOrder(vectorStore);
        order.verify(vectorStore).add(anyList());
        order.verify(vectorStore).delete(KnowledgeIngester.GENERATION_KEY + " != '" + generation + "'");
        verify(vectorStore, never()).delete("source == 'CloudWeaver 内部行政规定'");
        verify(vectorStore, never()).delete("source == 'CloudWeaver 运维助手使用指南'");
        verify(vectorStore, never()).delete("source == 'knowledge.txt'");
        verify(vectorStore, never()).delete("scope == '" + KnowledgeScopes.INTERNAL + "'");
        verify(vectorStore, never()).delete("scope == '" + KnowledgeScopes.CUSTOMER_SERVICE + "'");
        // mock 的 VectorStore 没有原生客户端：历史无代次片段清理跳过，不按主键删除任何向量
        verify(vectorStore, never()).delete(anyList());

        List<Document> internal = added.stream()
                .filter(d -> KnowledgeScopes.INTERNAL.equals(d.getMetadata().get("scope")))
                .toList();
        List<Document> customerService = added.stream()
                .filter(d -> KnowledgeScopes.CUSTOMER_SERVICE.equals(d.getMetadata().get("scope")))
                .toList();
        assertFalse(internal.isEmpty(), "内部制度域必须有片段");
        assertFalse(customerService.isEmpty(), "客服域必须有片段");
        assertEquals(chunks, internal.size() + customerService.size(), "切片只能属于已登记的域");

        assertTrue(internal.stream().allMatch(d ->
                "CloudWeaver 内部行政规定".equals(d.getMetadata().get("source"))));
        assertTrue(customerService.stream().allMatch(d ->
                "CloudWeaver 运维助手使用指南".equals(d.getMetadata().get("source"))));

        // 数据隔离硬约束：客服域的切片不得包含任何员工制度或内部机密内容
        assertTrue(customerService.stream().noneMatch(d -> textOf(d).contains("年假")
                        || textOf(d).contains("报销")
                        || textOf(d).contains("天枢")
                        || textOf(d).contains("010-88889999")),
                "客服域不得混入员工制度/内部机密");

        // Spring AI 2.0 的 Document.getText() 标注 @Nullable；无正文自然不含标题行
        assertTrue(added.stream().noneMatch(d -> textOf(d).contains("知识库：CloudWeaver")),
                "标题行不应进入任何切片正文");
    }

    /** 用户自己添加的资料也必须进入同一次切片和向量写入，并带上选择的分类与本次代次 */
    @Test
    @SuppressWarnings("unchecked")
    void ingestIncludesUserDocumentsWithChosenScope() throws IOException {
        VectorStore vectorStore = mock(VectorStore.class);
        KnowledgeDocumentStore store = new KnowledgeDocumentStore(tempDir.resolve("custom"));
        store.create("自建变更手册", "数据库变更前需要先备份，并通知值班人员确认窗口时间。", KnowledgeScopes.INTERNAL);
        store.create("新品客服话术", "您好，这款产品支持七天无理由退货，需要保留完整包装。", KnowledgeScopes.CUSTOMER_SERVICE);

        int chunks = new KnowledgeIngester(vectorStore, store).ingest();

        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(1)).add(captor.capture());
        List<Document> added = captor.getValue();
        assertEquals(chunks, added.size());

        verify(vectorStore, never()).delete("source == '自建变更手册'");
        verify(vectorStore, never()).delete("source == '新品客服话术'");
        Set<Object> generations = added.stream()
                .map(d -> d.getMetadata().get(KnowledgeIngester.GENERATION_KEY))
                .collect(Collectors.toSet());
        assertEquals(1, generations.size(), "用户资料与内置文档应共享同一代次");

        assertTrue(added.stream().anyMatch(d -> textOf(d).contains("数据库变更前需要先备份")
                && "自建变更手册".equals(d.getMetadata().get("source"))
                && KnowledgeScopes.INTERNAL.equals(d.getMetadata().get("scope"))
                && d.getMetadata().get(KnowledgeIngester.GENERATION_KEY) != null));
        assertTrue(added.stream().anyMatch(d -> textOf(d).contains("七天无理由退货")
                && "新品客服话术".equals(d.getMetadata().get("source"))
                && KnowledgeScopes.CUSTOMER_SERVICE.equals(d.getMetadata().get("scope"))
                && d.getMetadata().get(KnowledgeIngester.GENERATION_KEY) != null));
    }

    /**
     * embedding / 写入失败（如 Ollama 掉线）：旧索引原封不动，不执行"清旧代次"删除，
     * 只尝试清掉本代可能写入的半成品，异常继续抛给调用方。
     */
    @Test
    @SuppressWarnings("unchecked")
    void addFailureKeepsOldIndexAndOnlyCleansFailedGeneration() throws IOException {
        VectorStore vectorStore = mock(VectorStore.class);
        doThrow(new IllegalStateException("ollama unavailable")).when(vectorStore).add(anyList());
        KnowledgeIngester ingester = new KnowledgeIngester(vectorStore, new KnowledgeDocumentStore(tempDir));

        IllegalStateException ex = assertThrows(IllegalStateException.class, ingester::ingest);
        assertEquals("ollama unavailable", ex.getMessage());

        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(1)).add(captor.capture());
        Object generation = captor.getValue().get(0).getMetadata().get(KnowledgeIngester.GENERATION_KEY);
        assertTrue(generation instanceof String && !((String) generation).isBlank());

        verify(vectorStore, times(1)).delete(KnowledgeIngester.GENERATION_KEY + " == '" + generation + "'");
        verify(vectorStore, never()).delete(KnowledgeIngester.GENERATION_KEY + " != '" + generation + "'");
        verify(vectorStore, never()).delete(anyList());
        verify(vectorStore, never()).delete("scope == '" + KnowledgeScopes.INTERNAL + "'");
    }

    /** 写入失败后的半成品清理本身也失败：原异常照常抛出，清理异常挂在 suppressed 上不掩盖根因 */
    @Test
    void addFailureCleanupFailureIsAttachedAsSuppressed() throws IOException {
        VectorStore vectorStore = mock(VectorStore.class);
        doThrow(new IllegalStateException("embedding down")).when(vectorStore).add(anyList());
        doThrow(new IllegalStateException("milvus down")).when(vectorStore).delete(anyString());
        KnowledgeIngester ingester = new KnowledgeIngester(vectorStore, new KnowledgeDocumentStore(tempDir));

        IllegalStateException ex = assertThrows(IllegalStateException.class, ingester::ingest);
        assertEquals("embedding down", ex.getMessage(), "应抛出写入失败这个根因异常");
        assertEquals(1, ex.getSuppressed().length, "清理失败应挂在 suppressed 上");
        assertEquals("milvus down", ex.getSuppressed()[0].getMessage());
    }

    /**
     * 新代次写入成功后清理升级前无 indexGeneration 的历史片段：走原生客户端按
     * {@code metadata["indexGeneration"] is null} + 本 ingester 知识域查主键，再按主键删除。
     */
    @Test
    @SuppressWarnings("unchecked")
    void legacyUntaggedVectorsAreQueriedAndDeletedByPrimaryKey() throws IOException {
        VectorStore vectorStore = mock(VectorStore.class);
        MilvusServiceClient client = mock(MilvusServiceClient.class);
        QueryResults fakeRows = QueryResults.newBuilder()
                .addFieldsData(FieldData.newBuilder()
                        .setType(DataType.String)
                        .setFieldName("doc_id")
                        .setScalars(ScalarField.newBuilder()
                                .setStringData(StringArray.newBuilder()
                                        .addData("legacy-doc-1")
                                        .addData("legacy-doc-2"))))
                .build();
        when(client.query(any(QueryParam.class))).thenReturn(R.success(fakeRows));
        doReturn(Optional.of(client)).when(vectorStore).getNativeClient();

        int chunks = new KnowledgeIngester(vectorStore, new KnowledgeDocumentStore(tempDir)).ingest();

        ArgumentCaptor<QueryParam> queryCaptor = ArgumentCaptor.forClass(QueryParam.class);
        verify(client, times(1)).query(queryCaptor.capture());
        QueryParam query = queryCaptor.getValue();
        assertEquals("aiops_knowledge", query.getCollectionName());
        assertEquals(List.of("doc_id"), query.getOutFields());
        assertEquals(KnowledgeIngester.LEGACY_QUERY_EXPR, query.getExpr());
        assertTrue(query.getExpr().contains("metadata[\"indexGeneration\"] is null"),
                "缺键必须用 is null 判定（!= 不匹配缺键行）");
        assertTrue(query.getExpr().contains("\"" + KnowledgeScopes.INTERNAL + "\"")
                        && query.getExpr().contains("\"" + KnowledgeScopes.CUSTOMER_SERVICE + "\""),
                "历史清理只能限定在本 ingester 负责的知识域内");

        // 新代次写入、旧代次过滤删除、历史片段按主键删除：三件事都发生且按主键删的是查出来的那两条
        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(1)).add(captor.capture());
        assertEquals(chunks, captor.getValue().size());
        Object generation = captor.getValue().get(0).getMetadata().get(KnowledgeIngester.GENERATION_KEY);
        verify(vectorStore, times(1)).delete(KnowledgeIngester.GENERATION_KEY + " != '" + generation + "'");
        verify(vectorStore, times(1)).delete(List.of("legacy-doc-1", "legacy-doc-2"));
    }

    /** 两次 ingest 必须生成不同代次，否则第二次写入会把自己的新切片当成旧代次清掉 */
    @Test
    @SuppressWarnings("unchecked")
    void consecutiveIngestsUseDistinctGenerations() throws IOException {
        VectorStore vectorStore = mock(VectorStore.class);
        KnowledgeIngester ingester = new KnowledgeIngester(vectorStore, new KnowledgeDocumentStore(tempDir));

        ingester.ingest();
        ingester.ingest();

        ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(2)).add(captor.capture());
        Object first = captor.getAllValues().get(0).get(0).getMetadata().get(KnowledgeIngester.GENERATION_KEY);
        Object second = captor.getAllValues().get(1).get(0).getMetadata().get(KnowledgeIngester.GENERATION_KEY);
        assertNotEquals(first, second, "每次 ingest 必须使用新的代次");
    }

    private static String textOf(Document document) {
        String text = document.getText();
        return text == null ? "" : text;
    }
}