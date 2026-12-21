package com.aiops.aiopscopilot.service;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.aiops.aiopscopilot.common.audit.AuditLogger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 本地数据备份：助手头像、用户自建知识资料与 AIOps 运行状态完整复制，且按保留份数清理旧备份。 */
class AvatarBackupServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void backupCopiesAvatarsKnowledgeAndStateAndRetainsConfiguredCount() throws Exception {
        Path avatars = tempDir.resolve("assistant-avatars");
        Files.createDirectories(avatars);
        Files.writeString(avatars.resolve("assistant-rag.png"), "fake-png");

        Path knowledge = tempDir.resolve("knowledge-docs");
        Files.createDirectories(knowledge);
        Files.writeString(knowledge.resolve("documents.json"), "[{\"title\":\"自建变更手册\"}]");

        Path state = tempDir.resolve("aiops-state");
        Files.createDirectories(state);
        Files.writeString(state.resolve("diagnosis-tasks.json"), "[]");
        Files.writeString(state.resolve("incidents.json"), "[]");

        Path backups = tempDir.resolve("backups");
        AvatarBackupService service = newService(avatars, knowledge, state, backups, 2, true);

        Path first = service.backupNow();
        assertTrue(Files.isRegularFile(first.resolve("assistant-avatars/assistant-rag.png")));
        assertTrue(Files.isRegularFile(first.resolve("knowledge-docs/documents.json")),
                "用户自建知识资料是唯一副本，必须进备份");
        assertTrue(Files.isRegularFile(first.resolve("aiops-state/diagnosis-tasks.json")),
                "AIOps 运行状态必须进备份");
        assertTrue(Files.isRegularFile(first.resolve("aiops-state/incidents.json")));

        Thread.sleep(5);
        Path second = service.backupNow();
        Thread.sleep(5);
        Path third = service.backupNow();

        assertTrue(Files.isRegularFile(second.resolve("assistant-avatars/assistant-rag.png")));
        assertTrue(Files.isRegularFile(second.resolve("knowledge-docs/documents.json")));
        assertTrue(Files.isRegularFile(second.resolve("aiops-state/diagnosis-tasks.json")));
        assertTrue(Files.isRegularFile(third.resolve("assistant-avatars/assistant-rag.png")));
        assertTrue(Files.isRegularFile(third.resolve("knowledge-docs/documents.json")));
        assertTrue(Files.isRegularFile(third.resolve("aiops-state/diagnosis-tasks.json")));
        long kept;
        try (var stream = Files.list(backups)) {
            kept = stream.filter(Files::isDirectory).count();
        }
        assertTrue(kept <= 2, "只保留最近 2 份备份，实际 " + kept);
        assertFalse(Files.exists(first), "最旧的超额备份应被清理");
    }

    @Test
    void missingSourceDirectoriesAreSkipped() throws Exception {
        Path avatars = tempDir.resolve("assistant-avatars");
        Files.createDirectories(avatars);
        Files.writeString(avatars.resolve("assistant-rag.png"), "fake-png");
        Path backups = tempDir.resolve("backups");
        // 知识资料与 AIOps 运行状态目录尚不存在（新部署或未写入过数据）
        AvatarBackupService service = newService(avatars,
                tempDir.resolve("no-knowledge"), tempDir.resolve("no-state"), backups, 7, true);

        Path dir = service.backupNow();

        assertTrue(Files.isRegularFile(dir.resolve("assistant-avatars/assistant-rag.png")));
        assertFalse(Files.exists(dir.resolve("knowledge-docs")), "缺失的源目录不应生成空备份目录");
        assertFalse(Files.exists(dir.resolve("aiops-state")));
    }

    @Test
    void disabledSchedulerDoesNothing() throws Exception {
        Path backups = tempDir.resolve("backups");
        AvatarBackupService service = newService(tempDir.resolve("no-avatar"),
                tempDir.resolve("no-knowledge"), tempDir.resolve("no-state"), backups, 2, false);

        service.scheduledBackup();

        assertFalse(Files.exists(backups));
    }

    private static AvatarBackupService newService(Path avatars, Path knowledge, Path state,
            Path backups, int retain, boolean enabled) {
        return new AvatarBackupService(new AuditLogger(),
                avatars.toString(), knowledge.toString(), state.toString(),
                backups.toString(), retain, enabled);
    }
}