package com.aiops.aiopscopilot.controller;

import java.nio.file.Path;

import org.jspecify.annotations.NullMarked;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.aiops.aiopscopilot.common.audit.AuditLogger;
import com.aiops.aiopscopilot.common.result.Result;
import com.aiops.aiopscopilot.service.AvatarBackupService;

/** 运维接口：手动触发一次本地数据备份（助手头像 + 用户自建知识资料 + AIOps 运行状态；与定时任务共用同一实现，接口路径保留兼容）。 */
@NullMarked
@RestController
public class AvatarBackupController {

    private final AvatarBackupService backupService;
    private final AuditLogger auditLogger;

    public AvatarBackupController(AvatarBackupService backupService, AuditLogger auditLogger) {
        this.backupService = backupService;
        this.auditLogger = auditLogger;
    }

    /** POST /api/admin/backup —— 返回本次备份目录名（位于 data/backups/ 下）。 */
    @PostMapping("/api/admin/backup")
    public Result<String> backup() {
        Path dir = backupService.backupNow();
        auditLogger.backupFinished(dir.getFileName().toString(), "manual", "OK");
        return Result.success(dir.getFileName().toString());
    }
}
