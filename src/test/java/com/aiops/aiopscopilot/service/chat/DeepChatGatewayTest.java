package com.aiops.aiopscopilot.service.chat;

import java.util.List;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 降级链的契约：远程按顺序试，流式只在首包前切换，已吐字则如实报错。
 * 用 model 名区分后端，客户端为 null——网关自身不碰 ChatClient，只负责编排。
 */
class DeepChatGatewayTest {

    private static DeepChatGateway.Backend backend(String model) {
        return new DeepChatGateway.Backend("zhipu", model, null, null);
    }

    private final DeepChatGateway.Backend primary = backend("glm-4.7-flash");
    private final DeepChatGateway.Backend secondary = backend("glm-4-flash-250414");
    private final DeepChatGateway.Backend local = backend("deepseek-r1:8b");

    @Test
    void streamFallsThroughRemotesBeforeFirstToken() {
        DeepChatGateway gateway = new DeepChatGateway(local, List.of(primary, secondary));

        List<String> result = gateway.stream(b -> {
                    if (b == primary) {
                        return Flux.error(new RuntimeException("429 访问量过大"));
                    }
                    return Flux.just(b.model());
                })
                .collectList().block();

        assertEquals(List.of("glm-4-flash-250414"), result);
    }

    @Test
    void streamFallsToLocalWhenAllRemotesFailBeforeFirstToken() {
        DeepChatGateway gateway = new DeepChatGateway(local, List.of(primary, secondary));

        List<String> result = gateway.stream(b -> b == local
                        ? Flux.just("本地兜底")
                        : Flux.error(new RuntimeException("429 访问量过大")))
                .collectList().block();

        assertEquals(List.of("本地兜底"), result);
    }

    @Test
    void streamDoesNotSwitchBackendAfterContentEmitted() {
        DeepChatGateway gateway = new DeepChatGateway(local, List.of(primary, secondary));

        Flux<String> flux = gateway.stream(b -> b == primary
                ? Flux.just("已输出片段").concatWith(Flux.error(new RuntimeException("中途断流")))
                : Flux.just("不该出现"));

        assertThrows(RuntimeException.class, () -> flux.collectList().block());
    }

    @Test
    void callFallsBackThroughRemotesToLocal() {
        DeepChatGateway gateway = new DeepChatGateway(local, List.of(primary, secondary));

        String answer = gateway.call(b -> {
            if (b != local) {
                throw new RuntimeException("远程不可用");
            }
            return "本地答案";
        });

        assertEquals("本地答案", answer);
    }

    @Test
    void callUsesSecondRemoteWhenPrimaryFails() {
        DeepChatGateway gateway = new DeepChatGateway(local, List.of(primary, secondary));

        String answer = gateway.call(b -> {
            if (b == primary) {
                throw new RuntimeException("429");
            }
            return b.model();
        });

        assertEquals("glm-4-flash-250414", answer);
    }

    @Test
    void callWithBackendReturnsActualBackendAndReportsFallback() {
        List<String> fallbacks = new java.util.ArrayList<>();
        DeepChatGateway gateway = new DeepChatGateway(local, List.of(primary, secondary),
                (from, to, reason) -> fallbacks.add(from + "->" + to));

        DeepChatGateway.CallResult<String> result = gateway.callWithBackend(b -> {
            if (b == primary) {
                throw new RuntimeException("429");
            }
            return b.model();
        });

        assertEquals("glm-4-flash-250414", result.backend().model());
        assertEquals(List.of("glm-4.7-flash->glm-4-flash-250414"), fallbacks);
    }

    @Test
    void chainListsRemoteFallbackAndLocalInOrder() {
        DeepChatGateway gateway = new DeepChatGateway(local, List.of(primary, secondary));

        assertEquals(List.of(
                "zhipu:glm-4.7-flash",
                "zhipu:glm-4-flash-250414",
                "zhipu:deepseek-r1:8b"), gateway.chain());
    }

    @Test
    void localOnlyNeverUsesRemote() {
        DeepChatGateway gateway = DeepChatGateway.localOnly(null, "deepseek-r1:8b");

        assertFalse(gateway.remoteActive());
        assertEquals("deepseek-r1:8b", gateway.activeModelName("deepseek-r1:8b"));
        assertEquals(List.of("本地"), gateway.stream(b -> Flux.just("本地")).collectList().block());
    }

    @Test
    void activeModelNameFollowsFirstRemote() {
        DeepChatGateway gateway = new DeepChatGateway(local, List.of(primary, secondary));

        assertTrue(gateway.remoteActive());
        assertEquals("glm-4.7-flash", gateway.activeModelName("deepseek-r1:8b"));
        assertEquals("zhipu", gateway.activeProvider());
    }

    @Test
    void callRemoteOnlyFallsBackAcrossRemotesButNeverToLocal() {
        DeepChatGateway gateway = new DeepChatGateway(local, List.of(primary, secondary));

        String answer = gateway.callRemoteOnly(b -> {
            if (b == primary) {
                throw new RuntimeException("429");
            }
            return b == secondary ? "远程降级档" : "本地兜底";
        });

        assertEquals("远程降级档", answer);
    }

    @Test
    void callRemoteOnlyFailsWhenNoRemoteConfigured() {
        DeepChatGateway gateway = DeepChatGateway.localOnly(null, "deepseek-r1:8b");

        assertThrows(IllegalStateException.class, () -> gateway.callRemoteOnly(b -> "本地不应被调用"));
    }
}
