package com.aiops.aiopscopilot.service.chat;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import com.aiops.aiopscopilot.common.exception.BusinessException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 助手头像仓库：居中裁成 1:1 正方形、边长最大 256px 并写 PNG、成功后返回版本号、
 * 替换后版本变化、删除即不可读。
 * <p>
 * 成功保存必须返回版本号而不是 500——临时文件清理曾把已 move 的 null 路径传给
 * {@code Files.deleteIfExists}，会把所有上传打成"系统内部错误"（文件其实已落盘）。
 */
class AssistantAvatarStoreTest {

    @TempDir
    Path tempDir;

    private static byte[] png(int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(new Color(120, 90, 200));
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static MockMultipartFile upload(byte[] bytes) {
        return new MockMultipartFile("file", "avatar.png", "image/png", bytes);
    }

    private static byte[] jpeg(int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(new Color(120, 90, 200));
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }

    @Test
    void successfulSaveReturnsVersionAndCropsToSquare256() throws Exception {
        AssistantAvatarStore store = new AssistantAvatarStore(tempDir);

        String version = store.save("assistant-rag", upload(png(800, 600)));

        assertTrue(store.exists("assistant-rag"));
        assertEquals(version, store.version("assistant-rag"), "保存返回值必须与落盘版本一致");
        BufferedImage saved = ImageIO.read(tempDir.resolve("assistant-rag.png").toFile());
        assertEquals(256, saved.getWidth(), "正方形边长压到 256px");
        assertEquals(256, saved.getHeight(), "宽高必须相等");
    }

    @Test
    void portraitImageIsCenterCroppedToSquare() throws Exception {
        AssistantAvatarStore store = new AssistantAvatarStore(tempDir);

        store.save("assistant-rag", upload(png(600, 800)));

        BufferedImage saved = ImageIO.read(tempDir.resolve("assistant-rag.png").toFile());
        assertEquals(256, saved.getWidth());
        assertEquals(256, saved.getHeight());
    }

    @Test
    void jpegInputIsConvertedToPngAvatar() throws Exception {
        AssistantAvatarStore store = new AssistantAvatarStore(tempDir);

        store.save("assistant-rag", new MockMultipartFile("file", "avatar.jpg", "image/jpeg",
                jpeg(400, 300)));

        assertTrue(Files.exists(tempDir.resolve("assistant-rag.png")));
        assertFalse(Files.exists(tempDir.resolve("assistant-rag.jpg")));
        BufferedImage saved = ImageIO.read(tempDir.resolve("assistant-rag.png").toFile());
        assertEquals(256, saved.getWidth());
        assertEquals(256, saved.getHeight());
    }

    @Test
    void replacingAvatarChangesVersion() throws Exception {
        AssistantAvatarStore store = new AssistantAvatarStore(tempDir);
        String first = store.save("assistant-rag", upload(png(300, 300)));
        Thread.sleep(20);

        String second = store.save("assistant-rag", upload(png(400, 200)));

        assertNotEquals(first, second, "换头像后版本必须变化，前端缓存才能失效");
        assertEquals(second, store.version("assistant-rag"));
    }

    @Test
    void deleteRemovesFileAndVersion() throws Exception {
        AssistantAvatarStore store = new AssistantAvatarStore(tempDir);
        store.save("assistant-rag", upload(png(120, 120)));

        store.delete("assistant-rag");

        assertFalse(store.exists("assistant-rag"));
        assertNull(store.version("assistant-rag"));
        assertFalse(Files.exists(tempDir.resolve("assistant-rag.png")));
    }

    @Test
    void rejectsEmptyAndNonImageUploads() {
        AssistantAvatarStore store = new AssistantAvatarStore(tempDir);

        assertEquals(400, assertThrows(BusinessException.class,
                () -> store.save("assistant-rag", upload(new byte[0]))).getCode());
        assertEquals(400, assertThrows(BusinessException.class,
                () -> store.save("assistant-rag", upload("not an image".getBytes()))).getCode());
        assertFalse(store.exists("assistant-rag"), "被拒绝的上传不能留下半成品文件");
    }

    @Test
    void rejectsUnsafeAvatarId() {
        AssistantAvatarStore store = new AssistantAvatarStore(tempDir);

        assertEquals(400, assertThrows(BusinessException.class,
                () -> store.save("../evil", upload(new byte[] {1}))).getCode());
        assertEquals(400, assertThrows(BusinessException.class,
                () -> store.version("../evil")).getCode(), "路径穿越 id 不能读到任意文件");
    }
}