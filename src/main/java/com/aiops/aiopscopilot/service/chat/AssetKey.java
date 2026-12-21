package com.aiops.aiopscopilot.service.chat;

import java.util.List;

import org.jspecify.annotations.NullMarked;

/** 资产逻辑键：当前只有四种工作模式各自独立的助手头像。 */
@NullMarked
public record AssetKey(String ownerType, String ownerId, String slot) {

    public static final String OWNER_PROFILE = "profile";
    public static final String ASSISTANT_ID = "assistant";
    /** 四种工作模式各自独立的助手头像 id：assistant-rag / assistant-chat / assistant-ops / assistant-cs */
    public static final List<String> ASSISTANT_MODES = List.of("rag", "chat", "ops", "cs");
    public static final String AVATAR_SLOT = "avatar";

    /** 某个工作模式独立的助手头像。 */
    public static AssetKey assistantAvatar(String mode) {
        if (!isValidAssistantMode(mode)) {
            throw new IllegalArgumentException("不支持的助手模式：" + mode);
        }
        return new AssetKey(OWNER_PROFILE, ASSISTANT_ID + "-" + mode, AVATAR_SLOT);
    }

    public static boolean isValidAssistantMode(String mode) {
        return ASSISTANT_MODES.contains(mode);
    }

    public static boolean isAssistantOwnerId(String ownerId) {
        return ASSISTANT_MODES.stream()
                .anyMatch(mode -> (ASSISTANT_ID + "-" + mode).equals(ownerId));
    }

    public String cacheKey() {
        return ownerType + "|" + ownerId + "|" + slot;
    }
}