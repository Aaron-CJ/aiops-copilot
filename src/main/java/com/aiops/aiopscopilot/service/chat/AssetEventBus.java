package com.aiops.aiopscopilot.service.chat;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * 进程内资产事件总线。当前单实例直接广播；未来多实例换成 Redis/NATS 等共享总线，
 * 对外仍然是 {@link #stream()} 和 {@link #publish(AssetKey, String, boolean)} 两个方法。
 * <p>
 * 事件只用于失效通知，不携带图片字节；revision 单调递增，客户端可用它去重和忽略旧事件。
 */
@Component
@NullMarked
public class AssetEventBus {

    private static final Logger log = LoggerFactory.getLogger(AssetEventBus.class);
    private static final int BUFFER_CAPACITY = 256;

    private final Sinks.Many<AssetChange> sink =
            Sinks.many().multicast().onBackpressureBuffer(BUFFER_CAPACITY);
    private final AtomicLong revision = new AtomicLong();

    public AssetChange publish(AssetKey key, @Nullable String version, boolean deleted) {
        AssetChange change = new AssetChange(
                revision.incrementAndGet(), key.ownerType(), key.ownerId(),
                key.slot(), version, deleted, Instant.now().toString());
        Sinks.EmitResult result = sink.tryEmitNext(change);
        if (result.isFailure()) {
            log.warn("[AssetEventBus] 资产事件广播失败 {} {}：{}", key.ownerType(), key.ownerId(), result);
        }
        return change;
    }

    public Flux<AssetChange> stream() {
        return sink.asFlux();
    }

    public long currentRevision() {
        return revision.get();
    }
}
