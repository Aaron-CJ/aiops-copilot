package com.aiops.aiopscopilot.service.chat;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 交互流量信号灯：记录"人正在等模型回话"的时段，供 {@code OpsScheduler} 主动让路。
 * <p>
 * 为什么需要（2026-11-30 实测，本机 CPU 推理、Ollama NUM_PARALLEL=1，请求严格串行）：
 * <ul>
 * <li>巡检每轮 prompt 约 1300 token，仅 prompt 求值就要 30 秒上下（审计日志 280 轮：
 *     status=normal 轮次耗时 p50≈35s、p90≈54s，当时的 LLM 超时预算仅 45s，余量很薄，
 *     后已上调到 90s 覆盖冷启动）；</li>
 * <li>交互请求（对话/RAG/运维问答）一次生成 15~35 秒。巡检若恰好排在一个交互生成之后，
 *     排队 + 冷启动求值仍可能吃掉预算 → 计入"连续降级"→ 误报 LLM_UNAVAILABLE；</li>
 * <li>反过来交互请求排在巡检之后，用户白等最长 40 秒，体感"卡死"。</li>
 * </ul>
 * 所以沿用项目已有的"深度诊断运行 → 巡检让路"思路（物理约束相同：单 Ollama 串行，并发只会互相拖到超时）：
 * 巡检在一轮开始时若发现 {@link #shouldYield()} 为真，跳过 LLM 走硬阈值兜底且不计入 LLM 失效。
 * <p>
 * 让路条件 = 有交互请求在途，或最近一次交互活动距今不足让路窗口（{@code
 * aiops.inspection.interactive-yield-seconds}，默认 120 秒；配 0 则只在"在途"时让路）。
 * 留窗口的原因：一次运维问答交互约 40 秒（生成 + 阅读 + 输入），若只在"在途"时让路，
 * 巡检会挤进两回合之间并占用模型 35 秒左右，下一回合照样排队。窗口期内硬阈值兜底仍在值守
 * （死锁 / 堆>95% / QPS=0 / GC / CPU），且前端状态栏与审计日志都会显式标注"让路中"。
 * <p>
 * 线程安全：全部状态为原子类型 / volatile；{@link #begin()} 返回的句柄必须 close（调用方用
 * try-with-resources 保证，正常完成 / 出错 / 取消三种收尾都会走到）。
 */
@NullMarked
@Component
public class InteractiveTraffic {

    /** 默认让路窗口（秒）——约 3 个交互回合，覆盖"阅读 + 输入"的间隙 */
    public static final long DEFAULT_YIELD_SECONDS = 120;

    private final long yieldWindowMs;
    private final LongSupplier clockMillis;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicBoolean inspectionRunning = new AtomicBoolean();

    /** 最近一次交互活动的时间戳（毫秒）；-1 表示进程启动后还没有人用过 */
    private volatile long lastActivityAt = -1L;

    /** 容器注入用：多个构造器时必须显式标注，否则 Spring 会退回"找默认构造器" */
    @Autowired
    public InteractiveTraffic(
            @Value("${aiops.inspection.interactive-yield-seconds:" + DEFAULT_YIELD_SECONDS + "}") long yieldSeconds) {
        this(Math.max(0L, yieldSeconds) * 1000L, System::currentTimeMillis);
    }

    /** 测试用：直接给窗口与时钟 */
    InteractiveTraffic(long yieldWindowMs, LongSupplier clockMillis) {
        this.yieldWindowMs = Math.max(0L, yieldWindowMs);
        this.clockMillis = clockMillis;
    }

    /** 交互请求在途句柄：try-with-resources 或 finally 中 close，恰好一次 */
    public interface Activity extends AutoCloseable {
        @Override
        void close();
    }

    /** 一次交互请求开始：在途数 +1 并刷新活动时间 */
    public Activity begin() {
        inFlight.incrementAndGet();
        lastActivityAt = clockMillis.getAsLong();
        return () -> {
            lastActivityAt = clockMillis.getAsLong();
            inFlight.decrementAndGet();
        };
    }

    /** 巡检是否应当让路：有交互在途，或让路窗口内有过交互活动 */
    public boolean shouldYield() {
        if (inFlight.get() > 0) {
            return true;
        }
        long last = lastActivityAt;
        return last >= 0 && clockMillis.getAsLong() - last < yieldWindowMs;
    }

    public void inspectionStarted() {
        inspectionRunning.set(true);
    }

    public void inspectionFinished() {
        inspectionRunning.set(false);
    }

    public int inFlight() {
        return inFlight.get();
    }

    public boolean isInspectionRunning() {
        return inspectionRunning.get();
    }

    /** 是否正处于让路状态（窗口内）——供前端状态灯展示，与 {@link #shouldYield()} 同口径 */
    public boolean isYielding() {
        return shouldYield();
    }
}
