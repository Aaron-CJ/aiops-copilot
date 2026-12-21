package com.aiops.aiopscopilot.service.chat;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import com.aiops.aiopscopilot.common.exception.BusinessException;

/**
 * 助手头像仓库：四种工作模式各一个文件，居中裁成 1:1 正方形，边长最大 256px。
 * 独立于其它资产，便于给小头像独立的缓存失效与容量策略。
 * <p>
 * 头像按 1:1 裁切，无损 PNG 落盘：256px 的显示尺寸不变，避免二次有损压缩。
 */
@NullMarked
@Component
public class AssistantAvatarStore {

    private static final Logger log = LoggerFactory.getLogger(AssistantAvatarStore.class);
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    private static final long MAX_UPLOAD_BYTES = ImageStorageSupport.MAX_UPLOAD_BYTES;
    /** 头像目录总配额：256px 小图，128MB 足够放几十个模式的头像 */
    static final long MAX_TOTAL_BYTES = 128L * 1024 * 1024;
    private static final int MAX_EDGE = 256;

    private final Path dir;

    @Autowired
    public AssistantAvatarStore(
            @Value("${aiops.chat.avatar-dir:data/assistant-avatars}") String dir) {
        this(Path.of(dir.isBlank() ? "data/assistant-avatars" : dir));
    }

    AssistantAvatarStore(Path dir) {
        this.dir = dir;
    }

    /** 保存头像并返回版本号；前端用它拼缓存失效参数 */
    public synchronized String save(String avatarId, @Nullable MultipartFile upload) {
        Path target = fileOf(avatarId);
        if (upload == null || upload.isEmpty()) {
            throw new BusinessException(400, "请选择一张图片作为头像");
        }
        if (upload.getSize() > MAX_UPLOAD_BYTES) {
            throw new BusinessException(400, "头像不能超过 13MB");
        }
        ImageStorageSupport.PreparedImage prepared = ImageStorageSupport.prepare(upload);
        BufferedImage source;
        try (InputStream in = new ByteArrayInputStream(prepared.bytes())) {
            source = ImageIO.read(in);
        } catch (IOException e) {
            throw new BusinessException(400, "图片读取失败，请换一张 JPG/PNG 图片");
        }
        if (source == null) {
            throw new BusinessException(400, "无法识别的图片格式，请换一张 JPG/PNG 图片");
        }
        BufferedImage scaled = cropSquare(source);
        Path temp = null;
        try {
            Files.createDirectories(dir);
            // 目录快照要在临时文件创建前取，否则临时文件会被算两次
            long directoryBytes = directoryBytes();
            temp = Files.createTempFile(dir, "avatar-", ".png");
            writePng(scaled, temp);
            long replaced = fileBytes(target);
            long total = directoryBytes + Files.size(temp) - replaced;
            if (total > MAX_TOTAL_BYTES) {
                throw new BusinessException(400, "头像总容量已满（上限 128MB），请先删除不用的头像");
            }
            move(temp, target);
            temp = null;
            log.info("[AssistantAvatarStore] 头像已保存 {}：{}x{} -> {}x{}，PNG",
                    avatarId, source.getWidth(), source.getHeight(), scaled.getWidth(), scaled.getHeight());
        } catch (IOException e) {
            log.warn("[AssistantAvatarStore] 保存头像 {} 失败：{}", avatarId, e.toString(), e);
            throw new BusinessException(500, "头像保存失败，请稍后重试");
        } finally {
            if (temp != null) {
                deleteQuietly(temp);
            }
        }
        String version = version(avatarId);
        if (version == null) {
            throw new BusinessException(500, "头像保存后不可读");
        }
        return version;
    }

    public synchronized void delete(String avatarId) {
        deleteQuietly(fileOf(avatarId));
    }

    public synchronized Path file(String avatarId) {
        return fileOf(avatarId);
    }

    public synchronized boolean exists(String avatarId) {
        return Files.isRegularFile(fileOf(avatarId));
    }

    public synchronized @Nullable String version(String avatarId) {
        Path file = fileOf(avatarId);
        return Files.isRegularFile(file) ? versionOf(file) : null;
    }

    /** 居中裁成正方形，再把边长压到 256px；小图不放大，避免糊成一片 */
    private static BufferedImage cropSquare(BufferedImage source) {
        int width = source.getWidth();
        int height = source.getHeight();
        int sourceSize = Math.min(width, height);
        int sourceX = (width - sourceSize) / 2;
        int sourceY = (height - sourceSize) / 2;
        int targetSize = Math.max(1, (int) Math.round(
                sourceSize * Math.min(1.0, (double) MAX_EDGE / sourceSize)));
        boolean alpha = source.getColorModel().hasAlpha();
        BufferedImage target = new BufferedImage(targetSize, targetSize,
                alpha ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = target.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            if (!alpha) {
                graphics.setColor(java.awt.Color.DARK_GRAY);
                graphics.fillRect(0, 0, targetSize, targetSize);
            }
            graphics.drawImage(source,
                    sourceX, sourceY, sourceX + sourceSize, sourceY + sourceSize,
                    0, 0, targetSize, targetSize, null);
        } finally {
            graphics.dispose();
        }
        return target;
    }

    /** PNG 无损写盘，避免头像被二次有损压缩 */
    private static void writePng(BufferedImage image, Path file) throws IOException {
        try (OutputStream out = Files.newOutputStream(file)) {
            if (!ImageIO.write(image, "png", out)) {
                throw new IOException("PNG writer 不可用");
            }
        }
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 配额替换时扣掉旧文件；不存在按 0 */
    private static long fileBytes(Path file) throws IOException {
        return Files.isRegularFile(file) ? Files.size(file) : 0L;
    }

    private long directoryBytes() throws IOException {
        long total = 0L;
        try (var stream = Files.list(dir)) {
            for (Path path : stream.filter(Files::isRegularFile).toList()) {
                total += Files.size(path);
            }
        }
        return total;
    }

    private static @Nullable String versionOf(Path file) {
        try {
            CRC32 crc = new CRC32();
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) != -1) crc.update(buffer, 0, n);
            }
            return Files.getLastModifiedTime(file).toMillis() + "-" + Files.size(file) + "-" + crc.getValue();
        } catch (IOException e) {
            return null;
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("[AssistantAvatarStore] 删除头像文件失败：{}", e.toString());
        }
    }

    private Path fileOf(String avatarId) {
        if (avatarId == null || !SAFE_ID.matcher(avatarId).matches()) {
            throw new BusinessException(400, "头像 id 非法");
        }
        return dir.resolve(avatarId + "." + ImageStorageSupport.PNG_EXTENSION);
    }
}