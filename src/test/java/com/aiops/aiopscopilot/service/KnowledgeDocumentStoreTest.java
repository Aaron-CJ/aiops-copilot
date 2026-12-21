package com.aiops.aiopscopilot.service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.aiops.aiopscopilot.common.exception.BusinessException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KnowledgeDocumentStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void createListPersistAndDelete() {
        KnowledgeDocumentStore store = new KnowledgeDocumentStore(tempDir);
        KnowledgeDocumentStore.CustomDocument created = store.create(
                "机房巡检规范", "每天上午九点检查空调和 UPS 状态。", "internal");

        assertFalse(created.id().isBlank());
        List<KnowledgeDocumentStore.DocumentSummary> list = store.list();
        assertEquals(1, list.size());
        assertEquals("机房巡检规范", list.get(0).title());
        assertEquals(created.content().length(), list.get(0).charCount());
        assertTrue(list.get(0).preview().contains("每天上午九点"));

        // 重启后应从同一个 JSON 文件恢复
        KnowledgeDocumentStore reopened = new KnowledgeDocumentStore(tempDir);
        assertEquals(1, reopened.all().size());
        assertEquals("每天上午九点检查空调和 UPS 状态。", reopened.all().get(0).content());

        assertTrue(store.delete(created.id()));
        assertTrue(store.list().isEmpty());
    }

    @Test
    void corruptStoreFailsInsteadOfOverwritingOriginalFile() throws Exception {
        Path file = tempDir.resolve("documents.json");
        Files.writeString(file, "{broken json");

        KnowledgeDocumentStore store = new KnowledgeDocumentStore(tempDir);

        BusinessException readError = assertThrows(BusinessException.class, store::list);
        assertTrue(readError.getMessage().contains("知识资料读取失败"));
        BusinessException writeError = assertThrows(BusinessException.class,
                () -> store.create("新资料", "正文", "internal"));
        assertTrue(writeError.getMessage().contains("知识资料读取失败"));
        assertEquals("{broken json", Files.readString(file));
    }

    @Test
    void rejectsBlankTitleQuotesInvalidScopeAndDuplicateTitle() {
        KnowledgeDocumentStore store = new KnowledgeDocumentStore(tempDir);

        assertThrows(BusinessException.class, () -> store.create("  ", "正文", "internal"));
        assertThrows(BusinessException.class, () -> store.create("坏'标题", "正文", "internal"));
        assertThrows(BusinessException.class, () -> store.create("坏\"标题", "正文", "internal"));
        assertThrows(BusinessException.class, () -> store.create("标题", "正文", "unknown"));
        assertThrows(BusinessException.class, () -> store.create("标题", "  ", "internal"));

        store.create("巡检规范", "正文", "internal");
        BusinessException duplicate = assertThrows(BusinessException.class,
                () -> store.create("巡检规范", "另一份正文", "cs"));
        assertTrue(duplicate.getMessage().contains("同名"));
    }
}