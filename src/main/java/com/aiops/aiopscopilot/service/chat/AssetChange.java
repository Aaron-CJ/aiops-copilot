package com.aiops.aiopscopilot.service.chat;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** 资产版本事件：只携带控制面信息，图片本身仍由客户端按版本走普通 HTTP/blob 缓存。 */
@NullMarked
public record AssetChange(
        long revision,
        String ownerType,
        String ownerId,
        String slot,
        @Nullable String version,
        boolean deleted,
        String at) {
}