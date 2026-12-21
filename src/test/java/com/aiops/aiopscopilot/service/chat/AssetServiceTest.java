package com.aiops.aiopscopilot.service.chat;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AssetServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void saveDeletePublishesVersionEventsForModeAvatar() throws Exception {
        AssetEventBus events = new AssetEventBus();
        List<AssetChange> received = new CopyOnWriteArrayList<>();
        events.stream().subscribe(received::add);

        AssistantAvatarStore avatars = new AssistantAvatarStore(tempDir.resolve("avatars").toString());
        AssetService service = new AssetService(avatars, events);

        AssetKey rag = AssetKey.assistantAvatar("rag");
        String avatarVersion = service.save(rag, png("avatar.png", 256, 256));
        assertNotNull(avatarVersion);
        assertEquals(avatarVersion, service.version(rag));
        assertTrue(service.file(rag).isPresent());
        assertEquals("assistant-rag.png", service.file(rag).orElseThrow().getFileName().toString());
        assertEquals(1, received.size());
        assertEquals("profile", received.get(0).ownerType());
        assertEquals("assistant-rag", received.get(0).ownerId());
        assertEquals(avatarVersion, received.get(0).version());
        assertFalse(received.get(0).deleted());

        service.delete(rag);
        assertNull(service.version(rag));
        assertEquals(2, received.size());
        assertTrue(received.get(1).deleted());
        assertNull(received.get(1).version());
    }

    @Test
    void modeAvatarsAreIndependent() throws Exception {
        AssetEventBus events = new AssetEventBus();
        AssistantAvatarStore avatars = new AssistantAvatarStore(tempDir.resolve("avatars").toString());
        AssetService service = new AssetService(avatars, events);

        String ragVersion = service.save(AssetKey.assistantAvatar("rag"), png("rag.png", 128, 128));
        String chatVersion = service.save(AssetKey.assistantAvatar("chat"), png("chat.png", 256, 256));
        assertNotNull(ragVersion);
        assertNotNull(chatVersion);
        assertNotEquals(ragVersion, chatVersion, "不同模式头像必须是独立版本");
        for (String mode : AssetKey.ASSISTANT_MODES) {
            AssetKey key = AssetKey.assistantAvatar(mode);
            if (mode.equals("rag") || mode.equals("chat")) {
                assertTrue(service.file(key).isPresent());
                assertEquals("assistant-" + mode + ".png",
                        service.file(key).orElseThrow().getFileName().toString());
            } else {
                assertNull(service.version(key), "未设置的模式不应有头像：" + mode);
            }
        }

        String ragReplaced = service.save(AssetKey.assistantAvatar("rag"), png("rag2.png", 64, 64));
        assertNotEquals(ragVersion, ragReplaced, "替换 RAG 头像后版本必须变化");
        assertEquals(chatVersion, service.version(AssetKey.assistantAvatar("chat")),
                "只改 RAG 头像不能影响其它模式");

        service.delete(AssetKey.assistantAvatar("chat"));
        assertNull(service.version(AssetKey.assistantAvatar("chat")));
        assertEquals(ragReplaced, service.version(AssetKey.assistantAvatar("rag")));
    }

    private static MockMultipartFile png(String name, int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        image.getGraphics().fillRect(0, 0, width, height);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return new MockMultipartFile("file", name, "image/png", output.toByteArray());
    }
}