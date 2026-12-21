package com.aiops.aiopscopilot.service.chat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import com.aiops.aiopscopilot.common.exception.BusinessException;

/**
 * 统一资产服务：四种工作模式的助手头像都从这里读写版本。
 * <p>
 * 头像裁 1:1 到 256px 并不损 PNG 落盘；版本、缓存、事件、删除语义统一收敛在这一层。
 * <p>
 * 版本使用内容 SHA-256，而不是文件修改时间：备份恢复/复制文件不会造成全端无意义重拉。
 * 每个模式对应独立文件 `assistant-<mode>.png`，互不影响。
 */
@Component
@NullMarked
public class AssetService {

    private static final Logger log = LoggerFactory.getLogger(AssetService.class);

    private final AssistantAvatarStore avatarStore;
    private final AssetEventBus events;

    private final Map<String, CachedVersion> versionCache = new ConcurrentHashMap<>();

    public AssetService(AssistantAvatarStore avatarStore,
                        AssetEventBus events) {
        this.avatarStore = avatarStore;
        this.events = events;
    }

    /** 读取资产版本；没有文件返回 null。 */
    public @Nullable String version(AssetKey key) {
        Path file = file(key).orElse(null);
        if (file == null) {
            versionCache.remove(key.cacheKey());
            return null;
        }
        try {
            FileTime modified = Files.getLastModifiedTime(file);
            long size = Files.size(file);
            CachedVersion cached = versionCache.get(key.cacheKey());
            if (cached != null && cached.size() == size && cached.modified.equals(modified)) {
                return cached.version;
            }
            String version = sha256(file);
            versionCache.put(key.cacheKey(), new CachedVersion(size, modified, version));
            return version;
        } catch (IOException e) {
            log.warn("[AssetService] 读取资产版本失败 {}：{}", key.cacheKey(), e.toString());
            return null;
        }
    }

    public Optional<Path> file(AssetKey key) {
        requireAssistantAvatar(key);
        String id = key.ownerId();
        return avatarStore.exists(id) ? Optional.of(avatarStore.file(id)) : Optional.empty();
    }

    /** 保存资产并返回新的内容版本；成功落盘后才发布事件。 */
    public String save(AssetKey key, MultipartFile upload) {
        requireAssistantAvatar(key);
        avatarStore.save(key.ownerId(), upload);
        versionCache.remove(key.cacheKey());
        String version = version(key);
        if (version == null) {
            throw new BusinessException(500, "资产保存后不可读");
        }
        events.publish(key, version, false);
        return version;
    }

    /** 删除单个资产；即使文件原本不存在也发删除事件，保证其他设备清掉缓存。 */
    public void delete(AssetKey key) {
        requireAssistantAvatar(key);
        avatarStore.delete(key.ownerId());
        versionCache.remove(key.cacheKey());
        events.publish(key, null, true);
    }

    private static void requireAssistantAvatar(AssetKey key) {
        if (!AssetKey.OWNER_PROFILE.equals(key.ownerType()) || !AssetKey.isAssistantOwnerId(key.ownerId())) {
            throw new BusinessException(400, "未知的头像资产");
        }
    }

    private static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("JVM 缺少 SHA-256", e);
            }
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        }
    }

    private record CachedVersion(long size, FileTime modified, String version) {
    }
}