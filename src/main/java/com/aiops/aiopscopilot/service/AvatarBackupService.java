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
 * 本地数据备份：把本机上的"唯一副本"运行数据按时间戳分目录复制，自动清理超出保留份数的旧备份。
 * <p>
 * 覆盖三类数据（源目录不存在时跳过该类）：
 * <ul>
 *   <li>助手头像：{@code aiops.chat.avatar-dir}，备份到 {@code assistant-avatars/}</li>
 *   <li>用户自建知识资料：{@code aiops.knowledge.dir}（documents.json），备份到 {@code knowledge-docs/}</li>
 *   <li>AIOps 运行状态：{@code aiops.state-dir}（事件、深度诊断任务、诊断反馈），备份到 {@code aiops-state/}</li>
 * </ul>
 * 备份目录内子目录名固定，恢复时不依赖当前配置的源目录名（见 README「备份」一节）。
 * 类名与接口路径保留兼容。
 */
@NullMarked
@Service
public class AvatarBackupService {

    private static final Logger log = LoggerFactory.getLogger(AvatarBackupService.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    /** 备份目录内的固定子目录名，恢复时按此对回各源目录 */
    static final String AVATAR_BACKUP_DIR = "assistant-avatars";
    static final String KNOWLEDGE_BACKUP_DIR = "knowledge-docs";
    static final String STATE_BACKUP_DIR = "aiops-state";

    private final AuditLogger auditLogger;
    private final Path avatarDir;
    private final Path knowledgeDir;
    private final Path stateDir;
    private final Path backupRoot;
    private final int retain;
    private final boolean enabled;

    public AvatarBackupService(
            AuditLogger auditLogger,
            @Value("${aiops.chat.avatar-dir:data/assistant-avatars}") String avatarDir,
            @Value("${aiops.knowledge.dir:data/knowledge-docs}") String knowledgeDir,
            @Value("${aiops.state-dir:data/aiops-state}") String stateDir,
            @Value("${aiops.backup.dir:data/backups}") String backupDir,
            @Value("${aiops.backup.retain:7}") int retain,
            @Value("${aiops.backup.enabled:true}") boolean enabled) {
        this.auditLogger = auditLogger;
        this.avatarDir = resolveDir(avatarDir, "data/assistant-avatars");
        this.knowledgeDir = resolveDir(knowledgeDir, "data/knowledge-docs");
        this.stateDir = resolveDir(stateDir, "data/aiops-state");
        this.backupRoot = resolveDir(backupDir, "data/backups");
        this.retain = Math.max(1, retain);
        this.enabled = enabled;
    }

    private static Path resolveDir(String configured, String fallback) {
        return Path.of(configured.isBlank() ? fallback : configured).toAbsolutePath();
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
            log.error("[AvatarBackupService] 定时数据备份失败：{}", e.toString());
        }
    }

    /** 手动触发；返回本次备份目录。失败抛 500 让调用方明确知道没备份成功。 */
    public synchronized Path backupNow() {
        Path dir = backupRoot.resolve("backup-" + LocalDateTime.now().format(STAMP));
        try {
            Files.createDirectories(dir);
            copyIfDirectory(avatarDir, dir.resolve(AVATAR_BACKUP_DIR));
            copyIfDirectory(knowledgeDir, dir.resolve(KNOWLEDGE_BACKUP_DIR));
            copyIfDirectory(stateDir, dir.resolve(STATE_BACKUP_DIR));
            pruneOldBackups();
            log.info("[AvatarBackupService] 数据备份完成：{}", dir);
            return dir;
        } catch (IOException e) {
            throw new IllegalStateException("备份失败：" + e.getMessage(), e);
        }
    }

    private static void copyIfDirectory(Path source, Path target) throws IOException {
        if (Files.isDirectory(source)) {
            copyDirectory(source, target);
        } else {
            log.debug("[AvatarBackupService] 源目录不存在，跳过备份：{}", source);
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