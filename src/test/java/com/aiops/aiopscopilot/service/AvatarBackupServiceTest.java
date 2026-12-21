package com.aiops.aiopscopilot.service;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.aiops.aiopscopilot.common.audit.AuditLogger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 头像资源备份：助手头像目录完整复制，且按保留份数清理旧备份。 */
class AvatarBackupServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void backupCopiesAvatarDirectoryAndRetainsConfiguredCount() throws Exception {
        Path avatars = tempDir.resolve("assistant-avatars");
        Files.createDirectories(avatars);
        Files.writeString(avatars.resolve("assistant-rag.png"), "fake-png");

        Path backups = tempDir.resolve("backups");
        AvatarBackupService service = new AvatarBackupService(new AuditLogger(),
                avatars.toString(), backups.toString(), 2, true);

        Path first = service.backupNow();
        assertTrue(Files.isRegularFile(first.resolve("assistant-avatars/assistant-rag.png")));
        Thread.sleep(5);
        Path second = service.backupNow();
        Thread.sleep(5);
        Path third = service.backupNow();

        assertTrue(Files.isRegularFile(second.resolve("assistant-avatars/assistant-rag.png")));
        assertTrue(Files.isRegularFile(third.resolve("assistant-avatars/assistant-rag.png")));
        long kept;
        try (var stream = Files.list(backups)) {
            kept = stream.filter(Files::isDirectory).count();
        }
        assertTrue(kept <= 2, "只保留最近 2 份备份，实际 " + kept);
        assertFalse(Files.exists(first), "最旧的超额备份应被清理");
    }

    @Test
    void disabledSchedulerDoesNothing() throws Exception {
        Path backups = tempDir.resolve("backups");
        AvatarBackupService service = new AvatarBackupService(new AuditLogger(),
                tempDir.resolve("no-avatar").toString(), backups.toString(), 2, false);

        service.scheduledBackup();

        assertFalse(Files.exists(backups));
    }
}