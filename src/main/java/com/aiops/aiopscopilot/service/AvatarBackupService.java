package com.aiops.aiopscopilot.service;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.aiops.aiopscopilot.common.audit.AuditLogger;

/**
 * 头像资源备份：只拷贝助手头像目录，按时间戳分目录保存，自动清理超出保留份数的旧备份。
 * <p>
 * 不是 AIOps 核心数据备份：事件与诊断任务见 {@code AiopsStatePersistence}。
 */
@NullMarked
@Service
public class AvatarBackupService {

    private static final Logger log = LoggerFactory.getLogger(AvatarBackupService.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private final AuditLogger auditLogger;
    private final Path avatarDir;
    private final Path backupRoot;
    private final int retain;
    private final boolean enabled;

    public AvatarBackupService(
            AuditLogger auditLogger,
            @Value("${aiops.chat.avatar-dir:data/assistant-avatars}") String avatarDir,
            @Value("${aiops.backup.dir:data/backups}") String backupDir,
            @Value("${aiops.backup.retain:7}") int retain,
            @Value("${aiops.backup.enabled:true}") boolean enabled) {
        this.auditLogger = auditLogger;
        this.avatarDir = Path.of(avatarDir.isBlank() ? "data/assistant-avatars" : avatarDir).toAbsolutePath();
        this.backupRoot = Path.of(backupDir.isBlank() ? "data/backups" : backupDir).toAbsolutePath();
        this.retain = Math.max(1, retain);
        this.enabled = enabled;
    }

    /** 每天 03:17 自动备份；应用启动后不立刻跑，避免拖慢首屏。 */
    @Scheduled(cron = "${aiops.backup.cron:0 17 3 * * *}")
    public void scheduledBackup() {
        if (!enabled) {
            return;
        }
        try {
            Path dir = backupNow();
            auditLogger.backupFinished(dir.getFileName().toString(), "scheduled", "OK");
        } catch (RuntimeException e) {
            auditLogger.backupFinished("none", "scheduled", "FAILED: " + e.getMessage());
            log.error("[AvatarBackupService] 定时头像备份失败：{}", e.toString());
        }
    }

    /** 手动触发；返回本次备份目录。失败抛 500 让调用方明确知道没备份成功。 */
    public synchronized Path backupNow() {
        Path dir = backupRoot.resolve("backup-" + LocalDateTime.now().format(STAMP));
        try {
            Files.createDirectories(dir);
            if (Files.isDirectory(avatarDir)) {
                copyDirectory(avatarDir, dir.resolve(avatarDir.getFileName()));
            }
            pruneOldBackups();
            log.info("[AvatarBackupService] 头像备份完成：{}", dir);
            return dir;
        } catch (IOException e) {
            throw new IllegalStateException("备份失败：" + e.getMessage(), e);
        }
    }

    private static void copyDirectory(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(target.resolve(source.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, target.resolve(source.relativize(file).toString()),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void pruneOldBackups() throws IOException {
        try (Stream<Path> stream = Files.list(backupRoot)) {
            List<Path> dirs = stream.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith("backup-"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (int i = 0; i < dirs.size() - retain; i++) {
                deleteRecursively(dirs.get(i));
            }
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, @Nullable IOException e) throws IOException {
                if (e != null) {
                    throw e;
                }
                Files.deleteIfExists(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}