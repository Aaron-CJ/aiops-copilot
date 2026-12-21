package com.aiops.aiopscopilot.controller;

import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DebugController} 注入端点的行为测试（直接 new，不起 Spring 容器）。
 * <p>
 * 与 {@link DebugControllerWiringTest} 互补：后者锁"dev profile + 显式开关"的装配门控，
 * 本类锁端点自身的可观测行为。故意不测 deadlock/slow-request：前者会永久挂起真实线程、
 * 后者按设计 sleep 数十秒，属于演练手册里的人工验证项，不适合进秒级单测集。
 */
class DebugControllerTest {

    /**
     * cpu-spike 的入参钳制与代数终止：seconds 超上限钳到 60、threads 精确取 1；
     * 自旋循环体（含 Thread.onSpinWait 提示）真正跑起来后，reset 递增代数让线程退出，
     * 避免测试 JVM 留下 60 秒的后台自旋线程。
     */
    @Test
    void cpuSpikeClampsSecondsAndResetStopsSpinningThreads() throws InterruptedException {
        DebugController controller = new DebugController();
        String reply = controller.cpuSpike(999, 1);
        assertTrue(reply.contains("已启动 1 个自旋线程"), reply);
        assertTrue(reply.contains("持续 60 秒"), "seconds 超上限应钳到 60: " + reply);

        // 先确认线程真的进入自旋（否则 reset 时它还没启动，"归零"毫无意义）
        assertTrue(await(() -> controller.activeCpuSpikeThreads() == 1, 2000),
                "自旋线程必须在 2s 内启动");

        String reset = controller.resetInjections();
        assertTrue(reset.contains("已停止 CPU 毛刺"), reset);
        // reset 后必须观测到代数切换真的让线程退出，而不是只改了一个返回值
        assertTrue(await(() -> controller.activeCpuSpikeThreads() == 0, 2000),
                "reset 后自旋线程必须在 2s 内退出");
    }

    private static boolean await(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return condition.getAsBoolean();
    }
}
