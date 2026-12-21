package com.aiops.aiopscopilot.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * prod 安全启动自检的 fail-fast 契约：这是 prod 唯一的启动期安全防线，
 * 鉴权装配是"值语义"（token 非空才注册过滤器），守卫被误放宽时必须在这里被发现。
 */
class ProdSecurityGuardTest {

    @Test
    void blankTokenRejectsStartup() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new ProdSecurityGuard("  ", "strong-password"));

        assertTrue(error.getMessage().contains("AIOPS_API_TOKEN"), error.getMessage());
    }

    @Test
    void defaultMilvusPasswordRejectsStartup() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new ProdSecurityGuard("strong-token", ProdSecurityGuard.MILVUS_DEFAULT_PASSWORD));

        assertTrue(error.getMessage().contains("MILVUS_PASSWORD"), error.getMessage());
    }

    @Test
    void blankMilvusPasswordRejectsStartup() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new ProdSecurityGuard("strong-token", ""));

        assertTrue(error.getMessage().contains("非空"), error.getMessage());
    }

    @Test
    void validConfigurationStartsNormally() {
        assertDoesNotThrow(() -> new ProdSecurityGuard("strong-token", "strong-password"));
    }
}