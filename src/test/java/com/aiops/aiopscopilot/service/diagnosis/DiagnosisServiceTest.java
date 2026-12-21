package com.aiops.aiopscopilot.service.diagnosis;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import com.aiops.aiopscopilot.common.audit.AuditLogger;
import com.aiops.aiopscopilot.service.MetricsService;
import com.aiops.aiopscopilot.service.OpsAlertReporter;
import com.aiops.aiopscopilot.service.SnapshotCollector;
import com.aiops.aiopscopilot.service.chat.DeepChatGateway;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * DiagnosisService 纯单元测试：不启动 Spring 容器；
 * worker 通过 start()/stop() 手动控制，ChatClient 用动态代理伪造整条 fluent 链。
 */
class DiagnosisServiceTest {

    /** 与生产默认一致的可调参数（构造器已外部化，测试显式传值） */
    private static final int QUEUE_CAPACITY = 20;
    private static final int MAX_FINISHED_TASKS = 100;
    private static final long DEDUP_WINDOW_MINUTES = 10;

    private DiagnosisService service;

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.stop();
        }
    }

    private DiagnosisService newService(ChatClient chatClient, SnapshotCollector collector) {
        return newService(chatClient, collector, Duration.ofMinutes(15));
    }

    private DiagnosisService newService(ChatClient chatClient, SnapshotCollector collector,
                                        Duration workerTimeout) {
        return newService(chatClient, collector, workerTimeout, Duration.ZERO);
    }

    /**
     * zombieGrace 显式注入：默认 ZERO 保持"无超时即无宽限"的历史语义，
     * 僵尸宽限的让路行为由专属用例验证。
     */
    private DiagnosisService newService(ChatClient chatClient, SnapshotCollector collector,
                                        Duration workerTimeout, Duration zombieGrace) {
        AuditLogger audit = new AuditLogger();
        return new DiagnosisService(chatClient, collector, new OpsAlertReporter(audit), audit,
                new MetricsService(new SimpleMeterRegistry()), workerTimeout,
                QUEUE_CAPACITY, DEDUP_WINDOW_MINUTES, MAX_FINISHED_TASKS, zombieGrace);
    }

    /** 同指纹自动升级：PENDING 在途去重，第二次被拒 */
    @Test
    void escalatedSameFingerprintIsDeduplicated() {
        service = newService(null, null);
        Map<String, Object> snap = Map.of("cpuUsage", 0.95);

        DiagnosisTask first = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "CRITICAL|DEADLOCK;", snap, "first");
        DiagnosisTask second = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "CRITICAL|DEADLOCK;", snap, "second");

        assertNotNull(first);
        assertEquals(DiagnosisTask.Status.PENDING, first.status());
        assertNull(second, "同指纹有 PENDING 在途任务，必须拒绝重复升级");
    }

    /** RUNNING 在途同样去重（isDeduplicated 对 PENDING/RUNNING 两个状态都要拦截） */
    @Test
    void escalatedWhileSameFingerprintRunningIsDeduplicated() throws Exception {
        service = newService(null, null);
        Map<String, DiagnosisTask> store = taskStore();
        DiagnosisTask running = DiagnosisTask
                .pending("run1", DiagnosisTask.Trigger.PERSISTENT, "CRITICAL|DEADLOCK;", Map.of(), null)
                .withRunning();
        store.put("run1", running);

        DiagnosisTask rejected = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "CRITICAL|DEADLOCK;", Map.of(), null);
        assertNull(rejected, "同指纹任务 RUNNING 中也必须拒绝");
    }

    /** 不同指纹不受防抖影响 */
    @Test
    void escalatedDifferentFingerprintsAccepted() {
        service = newService(null, null);
        assertNotNull(service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|A;", Map.of(), "a"));
        assertNotNull(service.submitEscalated(
                DiagnosisTask.Trigger.LOW_CONFIDENCE, "FP|B;", Map.of(), "b"));
    }

    /**
     * 自动升级保护：生产快照所有目标指标都是 -1 时，submitEscalated 必须在入队前拒绝，
     * 并留下 SUPPRESSED 审计/指标；否则会重新走 15 分钟 r1 烧 CPU 的老路。
     */
    @Test
    void autoEscalationIsSuppressedWhenAllTargetMetricsAreUnobservable() {
        MetricsService metrics = mock(MetricsService.class);
        AuditLogger audit = mock(AuditLogger.class);
        DiagnosisService guarded = new DiagnosisService((ChatClient) null, null, mock(OpsAlertReporter.class),
                audit, metrics, Duration.ofMinutes(15), QUEUE_CAPACITY,
                DEDUP_WINDOW_MINUTES, MAX_FINISHED_TASKS, Duration.ZERO);
        Map<String, Object> blindSnapshot = Map.of("targets", Map.of(
                "app-a", Map.of("cpuUsage", -1.0, "blockedThreads", -1.0,
                        "heapUsage", -1.0, "qpsLast1m", -1.0, "gcCountLast5m", -1.0)));

        assertNull(guarded.submitEscalated(
                DiagnosisTask.Trigger.PARSE_FAIL, "PARSE_FAIL", blindSnapshot, "全 -1"),
                "指标全 -1 时自动升级必须被抑制，绝不能调用 r1");
        verify(metrics).recordDiagnosisSuppressed(
                DiagnosisTask.Trigger.PARSE_FAIL, "metrics_unobservable");
        verify(audit).deepDiagnosisSuppressed(
                DiagnosisTask.Trigger.PARSE_FAIL, "PARSE_FAIL", "metrics_unobservable");
    }

    /**
     * 可选严格远程模式（auto-requires-remote=true）：无远程模型的纯本地环境直接抑制自动升级；
     * 默认 false 时自动升级仍走完整降级链，由下方用例覆盖。
     */
    @Test
    void strictRemoteModeSuppressesAutoEscalationWhenOnlyLocalModelAvailable() {
        MetricsService metrics = mock(MetricsService.class);
        AuditLogger audit = mock(AuditLogger.class);
        DiagnosisService guarded = new DiagnosisService(
                DeepChatGateway.localOnly(null, "deepseek-r1:8b"), null,
                mock(OpsAlertReporter.class), audit, metrics, Duration.ofMinutes(15),
                QUEUE_CAPACITY, DEDUP_WINDOW_MINUTES, MAX_FINISHED_TASKS, Duration.ZERO, 1, true);

        assertNull(guarded.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "CRITICAL|DEADLOCK;",
                Map.of("cpuUsage", 0.99), "严格远程模式下不应自动唤醒 r1"));
        verify(metrics).recordDiagnosisSuppressed(
                DiagnosisTask.Trigger.PERSISTENT, "remote_model_required");
        verify(audit).deepDiagnosisSuppressed(
                DiagnosisTask.Trigger.PERSISTENT, "CRITICAL|DEADLOCK;", "remote_model_required");
    }

    /** 默认链路：两个远程模型都失败时，自动升级的深度诊断必须回落本地 r1 并成功产出报告 */
    @Test
    void autoEscalationFallsBackToLocalWhenAllRemotesFail() throws Exception {
        List<String> prompts = new ArrayList<>();
        ChatClient primary = fakeChatClient(new ArrayList<>(), null,
                new RuntimeException[]{new RuntimeException("glm-4.7-flash 连接超时")});
        ChatClient secondary = fakeChatClient(new ArrayList<>(), null,
                new RuntimeException[]{new RuntimeException("glm-4-flash-250414 429")});
        ChatClient localClient = fakeChatClient(prompts, new String[]{"# 本地兜底诊断报告"}, null);
        DeepChatGateway gateway = new DeepChatGateway(
                new DeepChatGateway.Backend("ollama", "deepseek-r1:8b", localClient, null),
                List.of(
                        new DeepChatGateway.Backend("zhipu", "glm-4.7-flash", primary, null),
                        new DeepChatGateway.Backend("zhipu", "glm-4-flash-250414", secondary, null)));

        service = new DiagnosisService(gateway, null, mock(OpsAlertReporter.class),
                mock(AuditLogger.class), mock(MetricsService.class), Duration.ofMinutes(1),
                QUEUE_CAPACITY, DEDUP_WINDOW_MINUTES, MAX_FINISHED_TASKS, Duration.ZERO, 1, false);
        service.start();

        DiagnosisTask task = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "CRITICAL|DEADLOCK;",
                Map.of("cpuUsage", 0.99), "远程全失败也必须回落本地 r1");
        assertNotNull(task);
        awaitStatus(task.taskId(), DiagnosisTask.Status.SUCCEEDED);
        assertEquals("# 本地兜底诊断报告", service.get(task.taskId()).report());
        assertEquals("deepseek-r1:8b", service.get(task.taskId()).model(),
                "任务终态必须记录实际兜底命中的本地模型名");
        assertFalse(prompts.isEmpty(), "本地兜底模型应收到诊断 Prompt");
    }

    /** 即使绕过了 OpsScheduler 的升级规则，ZERO_QPS 也必须在服务层被拦住 */
    @Test
    void zeroQpsFingerprintIsNeverAutoDiagnosed() {
        MetricsService metrics = mock(MetricsService.class);
        AuditLogger audit = mock(AuditLogger.class);
        DiagnosisService guarded = new DiagnosisService(
                DeepChatGateway.localOnly(null, "deepseek-r1:8b"), null,
                mock(OpsAlertReporter.class), audit, metrics, Duration.ofMinutes(15),
                QUEUE_CAPACITY, DEDUP_WINDOW_MINUTES, MAX_FINISHED_TASKS, Duration.ZERO, 1, false);

        assertNull(guarded.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "WARNING|APP=aiops-copilot;ZERO_QPS;",
                Map.of("cpuUsage", 0.1), "空闲误报不应唤醒 r1"));
        verify(metrics).recordDiagnosisSuppressed(
                DiagnosisTask.Trigger.PERSISTENT, "zero_qps_no_auto_diagnosis");
        verify(audit).deepDiagnosisSuppressed(
                DiagnosisTask.Trigger.PERSISTENT, "WARNING|APP=aiops-copilot;ZERO_QPS;",
                "zero_qps_no_auto_diagnosis");
    }

    /** 即使开启严格远程模式，手动提交仍允许使用本地模型（运维明确知情、按需触发） */
    @Test
    void manualSubmissionStillAllowedWhenOnlyLocalModelAvailable() {
        SnapshotCollector collector = mock(SnapshotCollector.class);
        when(collector.collect()).thenReturn(Map.of("cpuUsage", 0.1));
        service = new DiagnosisService(
                DeepChatGateway.localOnly(null, "deepseek-r1:8b"), collector,
                mock(OpsAlertReporter.class), mock(AuditLogger.class), mock(MetricsService.class),
                Duration.ofMinutes(15), QUEUE_CAPACITY, DEDUP_WINDOW_MINUTES,
                MAX_FINISHED_TASKS, Duration.ZERO, 1, true);

        assertNotNull(service.submitManual("手动诊断仍可使用本地模型"),
                "remote-only 闸门只应拦截自动升级，不能把人工入口也关掉");
    }

    /**
     * 同一指纹每小时最多自动提交一次：首个任务成功后再提交同指纹，必须被 hourly_cap 拒绝。
     * 防抖窗口设为 0，确保拒绝原因确实是每小时上限，而不是 10 分钟防抖。
     */
    @Test
    void hourlyCapRejectsSecondAutoEscalationForSameFingerprint() throws Exception {
        ChatClient fakeClient = fakeChatClient(new ArrayList<>(),
                new ArrayDeque<>(List.of("# 第一次诊断报告")));
        AuditLogger audit = mock(AuditLogger.class);
        MetricsService metrics = mock(MetricsService.class);
        service = new DiagnosisService(DeepChatGateway.localOnly(fakeClient, "local"), null,
                mock(OpsAlertReporter.class), audit, metrics, Duration.ofMinutes(1),
                QUEUE_CAPACITY, 0, MAX_FINISHED_TASKS, Duration.ZERO, 1, false);
        service.start();

        DiagnosisTask first = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|CAP;", Map.of("cpuUsage", 0.2), null);
        awaitStatus(first.taskId(), DiagnosisTask.Status.SUCCEEDED);

        assertNull(service.submitEscalated(
                        DiagnosisTask.Trigger.PERSISTENT, "FP|CAP;", Map.of("cpuUsage", 0.2), null),
                "同一指纹一小时内第二次自动升级必须被硬限流拒绝");
        verify(audit).deepDiagnosisRejected(
                DiagnosisTask.Trigger.PERSISTENT, "FP|CAP;", "hourly_cap");
    }

    /** 队列满（容量 20 且 worker 不启动）：第 21 个被拒 */
    @Test
    void queueFullRejectsNewTask() throws Exception {
        service = newService(null, null);
        int accepted = 0;
        for (int i = 0; i < QUEUE_CAPACITY; i++) {
            DiagnosisTask t = service.submitEscalated(
                    DiagnosisTask.Trigger.PERSISTENT, "FP|" + i + ";", Map.of(), null);
            if (t != null) accepted++;
        }
        DiagnosisTask overflow = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|OVERFLOW;", Map.of(), null);

        assertEquals(QUEUE_CAPACITY, accepted);
        assertNull(overflow, "有界队列满了必须拒绝，不能让 r1 任务无限堆积");
        // offer 失败必须回滚 tasks.put，被拒任务不能在 Map 里留下永不出队的幽灵条目
        assertEquals(QUEUE_CAPACITY, taskStore().size());
    }

    /** 手动提交绕过防抖，但绕不过有界队列——队列满时同样拒绝（防止手动接口打满 r1 队列） */
    @Test
    void manualSubmitAlsoRejectedWhenQueueFull() {
        SnapshotCollector collector = mock(SnapshotCollector.class);
        when(collector.collect()).thenReturn(Map.of("cpuUsage", 0.1));
        service = newService(null, collector);

        for (int i = 0; i < QUEUE_CAPACITY; i++) {
            assertNotNull(service.submitEscalated(
                    DiagnosisTask.Trigger.PERSISTENT, "FP|Q" + i + ";", Map.of(), null));
        }
        assertNull(service.submitManual("队列已满时手动也应被拒"));
    }

    /**
     * （2026-11-13）：手动提交为自动升级预留槽位——空闲槽位不足预留数（容量 1/4、至少 1）
     * 时手动先被拒，自动升级永远有槽可用。修复前手动旁路（dedup=false）无任何频率限制，
     * 一个脚本可瞬间填满队列，4.3 升级链路被 queue_full 静默饿死。
     */
    @Test
    void manualSubmitIsRateLimitedToReserveSlotsForAutoEscalation() {
        SnapshotCollector collector = mock(SnapshotCollector.class);
        when(collector.collect()).thenReturn(Map.of("cpuUsage", 0.1));
        service = newService(null, collector);

        int manualAccepted = 0;
        for (int i = 0; i < QUEUE_CAPACITY; i++) {
            if (service.submitManual("手动 m" + i) != null) {
                manualAccepted++;
            }
        }
        assertEquals(QUEUE_CAPACITY - QUEUE_CAPACITY / 4, manualAccepted,
                "手动提交最多占用 容量 - 预留（20-5=15）个槽位，之后必须被限流");

        // 预留槽位在手：自动升级仍然入队成功（这是本修复要保住的链路）
        assertNotNull(service.submitEscalated(
                        DiagnosisTask.Trigger.PERSISTENT, "CRITICAL|AUTO;", Map.of(), "auto"),
                "为自动升级预留的槽位必须可用");
        // 后续自动升级按常规队列语义继续入队（此时 pending=16，还有 4 个空位）
        assertNotNull(service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "CRITICAL|AUTO2;", Map.of(), "auto2"));
    }

    /** get 查询：存在返回任务，不存在返回 null */
    @Test
    void getReturnsTaskOrNull() {
        service = newService(null, null);
        DiagnosisTask t = service.submitEscalated(
                DiagnosisTask.Trigger.MANUAL, "manual", Map.of(), null);
        assertSame(t, service.get(t.taskId()));
        assertNull(service.get("not-exist"));
    }

    /** worker 成功路径：PENDING → RUNNING → SUCCEEDED，报告内容为 r1 输出，Prompt 带齐上下文（G4） */
    @Test
    void workerRunsTaskToSucceededWithFullPromptContext() throws Exception {
        List<String> capturedPrompts = new ArrayList<>();
        ChatClient fakeClient = fakeChatClient(capturedPrompts,
                new String[]{"# 深度报告\n根因：测试用例"}, null);
        service = newService(fakeClient, null);
        service.start();

        DiagnosisTask task = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|OK;",
                Map.of("cpuUsage", 0.99, "blockedThreads", 2.0), null);

        awaitStatus(task.taskId(), DiagnosisTask.Status.SUCCEEDED);
        DiagnosisTask done = service.get(task.taskId());
        assertEquals(DiagnosisTask.Status.SUCCEEDED, done.status());
        assertTrue(done.report().contains("测试用例"));
        assertNotNull(done.startedAt());
        assertNotNull(done.finishedAt());

        // Prompt 必须包含快照、trigger 中文标签、空 note 占位符、不可信数据声明、五段式要求
        assertEquals(1, capturedPrompts.size());
        String prompt = capturedPrompts.getFirst();
        assertTrue(prompt.contains("\"cpuUsage\":0.99"), "快照应序列化进 Prompt: " + prompt);
        assertTrue(prompt.contains("同一故障持续多个巡检周期未消除"), "PERSISTENT 标签缺失");
        assertTrue(prompt.contains("（无附加说明）"), "note=null 时应有占位符");
        assertTrue(prompt.contains("不可信数据"));
        assertTrue(prompt.contains("【需人工审批】"));
    }

    /** worker 失败路径：模型抛异常 → FAILED 终态且 error 有内容 */
    @Test
    void workerFailureMarksFailed() throws Exception {
        ChatClient fakeClient = fakeChatClient(new ArrayList<>(),
                null, new RuntimeException[]{new RuntimeException("simulated ollama down")});
        service = newService(fakeClient, null);
        service.start();

        DiagnosisTask task = service.submitEscalated(
                DiagnosisTask.Trigger.PARSE_FAIL, "PARSE_FAIL", Map.of(), null);
        awaitStatus(task.taskId(), DiagnosisTask.Status.FAILED);

        DiagnosisTask done = service.get(task.taskId());
        assertEquals(DiagnosisTask.Status.FAILED, done.status());
        assertTrue(done.error().contains("simulated ollama down"));
    }

    /** 前一个任务失败后 worker 不崩，继续消费后续任务（真正验证 keepsRunning） */
    @Test
    void workerContinuesConsumingAfterFailure() throws Exception {
        List<String> prompts = new ArrayList<>();
        Deque<Object> results = new ArrayDeque<>(List.of(
                new RuntimeException("first task must fail"),
                "# 第二个任务的报告"));
        ChatClient fakeClient = fakeChatClient(prompts, results);
        service = newService(fakeClient, null);
        service.start();

        DiagnosisTask first = service.submitEscalated(
                DiagnosisTask.Trigger.PARSE_FAIL, "FP|FAIL;", Map.of(), null);
        DiagnosisTask second = service.submitEscalated(
                DiagnosisTask.Trigger.LOW_CONFIDENCE, "FP|NEXT;", Map.of(), null);

        awaitStatus(first.taskId(), DiagnosisTask.Status.FAILED);
        awaitStatus(second.taskId(), DiagnosisTask.Status.SUCCEEDED);
        assertEquals("# 第二个任务的报告", service.get(second.taskId()).report());
    }

    /** 硬超时：模型调用永久挂死时按注入阈值快速 FAILED，不能等默认 15 分钟 */
    @Test
    void workerTimeoutMarksFailedAtConfiguredThreshold() throws Exception {
        Deque<Object> results = new ArrayDeque<>(List.of(new BlockingCall(10_000)));
        ChatClient hangingClient = fakeChatClient(new ArrayList<>(), results);
        service = newService(hangingClient, null, Duration.ofMillis(200));
        service.start();

        long t0 = System.currentTimeMillis();
        DiagnosisTask task = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|HANG;", Map.of(), null);
        awaitStatus(task.taskId(), DiagnosisTask.Status.FAILED);
        long elapsedMs = System.currentTimeMillis() - t0;

        DiagnosisTask done = service.get(task.taskId());
        assertTrue(done.error().contains("硬超时"), "error 应标明硬超时: " + done.error());
        assertTrue(elapsedMs < 3000,
                "必须按注入的 200ms 阈值超时，实际等了 " + elapsedMs + "ms（说明阈值未生效）");
    }

    /** 超时触发 future.cancel(true) 后 worker 不崩，继续消费队列里的下一个任务并成功 */
    @Test
    void workerContinuesConsumingAfterTimeout() throws Exception {
        Deque<Object> results = new ArrayDeque<>(List.of(
                new BlockingCall(10_000),
                "# 超时后的第二个任务报告"));
        ChatClient fakeClient = fakeChatClient(new ArrayList<>(), results);
        service = newService(fakeClient, null, Duration.ofMillis(200));
        service.start();

        DiagnosisTask first = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|HANG;", Map.of(), null);
        DiagnosisTask second = service.submitEscalated(
                DiagnosisTask.Trigger.LOW_CONFIDENCE, "FP|NEXT;", Map.of(), null);

        awaitStatus(first.taskId(), DiagnosisTask.Status.FAILED);
        awaitStatus(second.taskId(), DiagnosisTask.Status.SUCCEEDED);
        assertEquals("# 超时后的第二个任务报告", service.get(second.taskId()).report());
    }

    /**
     * （2026-11-14 审查修复 F2）硬超时放弃任务 ≠ Ollama 空闲：cancel 断不掉底层 HTTP，
     * 被放弃的调用（僵尸）仍占着串行推理通道——宽限期内 hasInflightTask 继续 true
     * （巡检继续让路走阈值兜底），宽限期外恢复 false。
     */
    @Test
    void hasInflightTaskStaysTrueDuringZombieGraceAfterTimeout() throws Exception {
        Deque<Object> results = new ArrayDeque<>(List.of(new BlockingCall(10_000)));
        ChatClient hangingClient = fakeChatClient(new ArrayList<>(), results);
        service = newService(hangingClient, null, Duration.ofMillis(200), Duration.ofMillis(700));
        service.start();

        DiagnosisTask task = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|HANG;", Map.of(), null);
        awaitStatus(task.taskId(), DiagnosisTask.Status.FAILED);
        assertTrue(service.hasInflightTask(),
                "任务已 FAILED 但僵尸调用仍可能占用 Ollama，宽限期内应继续让路");

        Thread.sleep(1_000); // 拨过 700ms 宽限期（留 300ms 余量抗调度抖动）
        assertFalse(service.hasInflightTask(), "僵尸宽限期外应恢复不让路");
    }

    /**
     * （2026-11-14 审查修复 F3）workerLoop 的 Throwable 兜底：模型调用路径的 Error 会被
     * Future 包装成 ExecutionException（属 Exception，走正常 FAILED），真正能杀死 worker 的
     * 是从 process 的 catch(Exception) 之外逃逸的 Error——本用例让快照序列化（buildDeepPrompt
     * 内部只捕 Exception）抛 OOM，验证任务被防御性收敛为 FAILED（worker_error）且 worker
     * 继续消费下一个任务。worker 是深度通道与"推理让路"语义的单点，一旦死亡所有任务
     * 永远 PENDING 且无自动恢复。
     */
    @Test
    void workerSurvivesErrorEscapingProcess() throws Exception {
        ChatClient fakeClient = fakeChatClient(new ArrayList<>(),
                new ArrayDeque<>(List.of("# Error 后的恢复任务报告")));
        service = newService(fakeClient, null);
        service.start();

        DiagnosisTask first = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|OOM;",
                Map.of("evil", new EvilSnapshotValue()), null);
        DiagnosisTask second = service.submitEscalated(
                DiagnosisTask.Trigger.LOW_CONFIDENCE, "FP|NEXT;", Map.of(), null);

        awaitStatus(first.taskId(), DiagnosisTask.Status.FAILED);
        assertTrue(service.get(first.taskId()).error().contains("worker_error"),
                "逃逸的 Error 应把任务防御性收敛为 FAILED: " + service.get(first.taskId()).error());
        awaitStatus(second.taskId(), DiagnosisTask.Status.SUCCEEDED);
        assertEquals("# Error 后的恢复任务报告", service.get(second.taskId()).report(),
                "Error 不允许杀死 worker，第二个任务必须继续被消费");
    }

    /** 快照序列化时抛 Error 的恶意值：模拟 OOM 等从 process 的 catch(Exception) 之外逃逸 */
    static final class EvilSnapshotValue {
        @SuppressWarnings("unused") // Jackson 按 bean 属性内省调用
        public String getVolatileField() {
            throw new OutOfMemoryError("simulated heap exhaustion");
        }
    }

    /**
     * （2026-11-14 审查修复 F4）任务终态后的簿记（审计/指标）抛异常时，不允许把一份
     * 耗时数分钟的成功报告改写成 FAILED（原实现 withSuccess 后的簿记在同一 try 内，
     * 簿记异常会进 catch 分支被 withFailure 覆盖 report=null），worker 也必须继续消费。
     */
    @Test
    void bookkeepingFailureKeepsSuccessReportAndWorkerAlive() throws Exception {
        Deque<Object> results = new ArrayDeque<>(List.of("# 第一份成功报告", "# 第二份成功报告"));
        ChatClient fakeClient = fakeChatClient(new ArrayList<>(), results);
        AuditLogger audit = mock(AuditLogger.class);
        doThrow(new RuntimeException("audit disk full")).when(audit)
                .deepDiagnosisFinished(anyString(), anyString(), anyString(), anyString(), anyLong());
        MetricsService metrics = mock(MetricsService.class);
        doThrow(new RuntimeException("registry down")).when(metrics)
                .recordDiagnosis(anyString(), anyString(), anyLong());
        service = new DiagnosisService(fakeClient, null, new OpsAlertReporter(audit), audit,
                metrics, Duration.ofMinutes(15), QUEUE_CAPACITY, DEDUP_WINDOW_MINUTES,
                MAX_FINISHED_TASKS, Duration.ZERO);
        service.start();

        DiagnosisTask first = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|BK1;", Map.of(), null);
        DiagnosisTask second = service.submitEscalated(
                DiagnosisTask.Trigger.LOW_CONFIDENCE, "FP|BK2;", Map.of(), null);

        awaitStatus(first.taskId(), DiagnosisTask.Status.SUCCEEDED);
        awaitStatus(second.taskId(), DiagnosisTask.Status.SUCCEEDED);
        assertEquals("# 第一份成功报告", service.get(first.taskId()).report(),
                "终态后的簿记异常不允许覆盖成功报告");
        assertEquals("# 第二份成功报告", service.get(second.taskId()).report(),
                "簿记异常不允许杀死 worker，第二个任务必须继续被消费");
    }

    /**
     * 容量 1 的边界：预留数不能超过 capacity-1，否则手动阈值变成 0，
     * 人工诊断端点会永久 503（容量 1 也该有一个手动入口）。
     * 同时锁定取舍：唯一槽位被手动任务占满后，自动升级只能被 queue_full 拒绝，
     * 这是容量 1 无法同时预留自动槽位的明确结果。
     */
    @Test
    void manualSubmitAllowedWhenQueueCapacityIsOne() {
        SnapshotCollector collector = mock(SnapshotCollector.class);
        when(collector.collect()).thenReturn(Map.of("cpuUsage", 0.1));
        AuditLogger audit = new AuditLogger();
        service = new DiagnosisService(null, collector, new OpsAlertReporter(audit), audit,
                new MetricsService(new SimpleMeterRegistry()), Duration.ofMinutes(15),
                1, DEDUP_WINDOW_MINUTES, MAX_FINISHED_TASKS, Duration.ZERO);

        assertNotNull(service.submitManual("容量 1 时手动入口也必须可用"),
                "预留槽位不得把容量 1 的手动阈值压成 0");
        assertNull(service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|CAP1-AFTER-MANUAL;",
                Map.of("cpuUsage", 0.1), null),
                "容量 1 的唯一槽位被手动任务占满后，自动升级必须被 queue_full 拒绝");
    }

    /**
     * 容量 1 的空闲槽位仍可供自动升级使用；只有队列已被占用时才拒绝。
     * 与上一条共同固定容量 1 的取舍，避免后续把 reservedAutoSlots 改回 1 又让手动入口 503。
     */
    @Test
    void autoEscalationUsesOnlySlotWhenQueueCapacityIsOneAndEmpty() {
        service = new DiagnosisService(null, null, new OpsAlertReporter(new AuditLogger()),
                new AuditLogger(), new MetricsService(new SimpleMeterRegistry()), Duration.ofMinutes(15),
                1, DEDUP_WINDOW_MINUTES, MAX_FINISHED_TASKS, Duration.ZERO);

        assertNotNull(service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|CAP1-AUTO;",
                Map.of("cpuUsage", 0.1), null),
                "容量 1 且队列空闲时，自动升级应可使用唯一槽位");
        assertNull(service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|CAP1-AUTO-FULL;",
                Map.of("cpuUsage", 0.1), null),
                "容量 1 的唯一槽位被占用后，自动升级必须被 queue_full 拒绝");
    }

    /** 手动提交不走防抖：同指纹（manual）可连续提交 */
    @Test
    void manualSubmitBypassesDedup() {
        SnapshotCollector collector = mock(SnapshotCollector.class);
        when(collector.collect()).thenReturn(Map.of("cpuUsage", 0.1));
        service = newService(null, collector);

        DiagnosisTask m1 = service.submitManual("第一次");
        DiagnosisTask m2 = service.submitManual("第二次");
        assertNotNull(m1);
        assertNotNull(m2);
        assertNotEquals(m1.taskId(), m2.taskId());
    }

    /** 最近任务列表：按创建时间倒序返回，limit 生效 */
    @Test
    void recentTasksAreNewestFirstAndLimited() throws Exception {
        service = newService(null, null);
        Map<String, DiagnosisTask> store = taskStore();
        store.put("old", standaloneTask("old", "2026-12-19T02:00:00Z"));
        store.put("new", standaloneTask("new", "2026-12-19T04:00:00Z"));
        store.put("mid", standaloneTask("mid", "2026-12-19T03:00:00Z"));

        assertEquals(List.of("new", "mid", "old"),
                service.recentTasks(10).stream().map(DiagnosisTask::taskId).toList());
        assertEquals(List.of("new", "mid"),
                service.recentTasks(2).stream().map(DiagnosisTask::taskId).toList());
    }

    /** limit 防御性收敛到 1..100：非法下限不抛错，超大上限不无界返回 */
    @Test
    void recentTasksLimitIsClamped() throws Exception {
        service = newService(null, null);
        Map<String, DiagnosisTask> store = taskStore();
        for (int i = 0; i < 105; i++) {
            store.put("t" + i, standaloneTask("t" + i,
                    String.format("2026-12-19T03:%02d:%02dZ", i / 60, i % 60)));
        }

        assertEquals(100, service.recentTasks(1000).size());
        assertEquals(1, service.recentTasks(0).size());
        assertEquals(1, service.recentTasks(-5).size());
    }

    private DiagnosisTask standaloneTask(String taskId, String createdAt) {
        return new DiagnosisTask(taskId, DiagnosisTask.Trigger.MANUAL, "manual", Map.of(), null,
                DiagnosisTask.Status.PENDING, null, null, Instant.parse(createdAt), null, null, null);
    }

    /** 任务完成后 10 分钟窗口内同指纹仍被拦截；窗口过期后放行（FINISHED 不算在途，时间窗兜底） */
    @Test
    void dedupWindowBlocksAfterFinishThenAllowsAfterExpiry() throws Exception {
        ChatClient fakeClient = fakeChatClient(new ArrayList<>(),
                new String[]{"报告"}, null);
        service = newService(fakeClient, null);
        service.start();

        DiagnosisTask first = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|WINDOW;", Map.of(), null);
        awaitStatus(first.taskId(), DiagnosisTask.Status.SUCCEEDED);

        // 已 FINISHED 但仍在窗口内：拒绝
        assertNull(service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|WINDOW;", Map.of(), null),
                "FINISHED 后 10 分钟窗口内应继续防抖");

        // 把窗口时间拨到 11 分钟前：放行（旧的终态任务仍在 store，但不是在途状态）
        Map<String, Instant> window = lastEscalatedMap();
        window.put("FP|WINDOW;", Instant.now().minusSeconds(11 * 60));
        DiagnosisTask retry = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|WINDOW;", Map.of(), null);
        assertNotNull(retry, "防抖窗口过期后应允许重新升级");
    }

    /** 终态任务超过上限时淘汰一批，回到上限以内 */
    @Test
    void finishedTasksArePrunedBeyondLimit() throws Exception {
        service = newService(null, null);
        Map<String, DiagnosisTask> store = taskStore();
        for (int i = 0; i < MAX_FINISHED_TASKS + 1; i++) {
            store.put("old" + i, DiagnosisTask
                    .pending("old" + i, DiagnosisTask.Trigger.MANUAL, "manual", Map.of(), null)
                    .withSuccess("report " + i));
        }

        DiagnosisTask fresh = service.submitEscalated(
                DiagnosisTask.Trigger.PERSISTENT, "FP|FRESH;", Map.of(), null);

        assertNotNull(fresh);
        long finishedCount = store.values().stream()
                .filter(t -> t.finishedAt() != null).count();
        assertEquals(MAX_FINISHED_TASKS, finishedCount,
                "终态任务应被淘汰到上限以内");
        assertTrue(store.containsKey(fresh.taskId()));
    }

    /** prune 只淘汰终态任务，绝不能误删在途（PENDING/RUNNING）任务 */
    @Test
    void pruneNeverEvictsInFlightTasks() throws Exception {
        service = newService(null, null);
        Map<String, DiagnosisTask> store = taskStore();
        for (int i = 0; i < MAX_FINISHED_TASKS + 5; i++) {
            store.put("old" + i, DiagnosisTask
                    .pending("old" + i, DiagnosisTask.Trigger.MANUAL, "manual", Map.of(), null)
                    .withSuccess("report " + i));
        }
        // 直接塞两个在途任务到 Map（不入队，避免占用队列容量），prune 后必须仍在
        store.put("p1", DiagnosisTask.pending("p1", DiagnosisTask.Trigger.MANUAL, "FP|P;", Map.of(), null));
        store.put("r1", DiagnosisTask.pending("r1", DiagnosisTask.Trigger.MANUAL, "FP|R;", Map.of(), null).withRunning());

        service.submitEscalated(DiagnosisTask.Trigger.PERSISTENT, "FP|FRESH;", Map.of(), null);

        assertNotNull(store.get("p1"), "PENDING 在途任务不得被淘汰");
        assertEquals(DiagnosisTask.Status.PENDING, store.get("p1").status());
        assertNotNull(store.get("r1"), "RUNNING 在途任务不得被淘汰");
        assertEquals(DiagnosisTask.Status.RUNNING, store.get("r1").status());
    }

    /** start()/stop() 生命周期：worker 正常终止，不挂起调用线程 */
    @Test
    void startStopLifecycleTerminatesWorker() throws Exception {
        service = newService(fakeChatClient(new ArrayList<>(), new String[]{"x"}, null), null);
        service.start();
        service.stop();
        ExecutorService executor = (ExecutorService) field("worker").get(service);
        assertTrue(executor.isTerminated(), "stop 后 worker 线程池应在 5 秒内终止");
    }

    // ==================== 辅助方法 ====================

    /** 异步任务状态等待上限：fake 客户端毫秒级返回，5s 足以覆盖 CI 抖动 */
    private static final long AWAIT_TIMEOUT_MS = 5_000;

    /** 有界轮询（非忙等）：每 50ms 查一次状态，超时即失败并附上当前状态便于定位 */
    private void awaitStatus(String taskId, DiagnosisTask.Status expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            DiagnosisTask t = service.get(taskId);
            if (t != null && t.status() == expected) {
                return;
            }
            Thread.sleep(50);
        }
        DiagnosisTask current = service.get(taskId);
        fail("任务 " + taskId + " 未在 " + AWAIT_TIMEOUT_MS + "ms 内达到 " + expected
                + "，当前状态=" + (current == null ? "null" : current.status()));
    }

    @SuppressWarnings("unchecked")
    private Map<String, DiagnosisTask> taskStore() throws Exception {
        return (Map<String, DiagnosisTask>) field("tasks").get(service);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Instant> lastEscalatedMap() throws Exception {
        return (Map<String, Instant>) field("lastEscalatedAt").get(service);
    }

    private Field field(String name) throws NoSuchFieldException {
        Field f = DiagnosisService.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    /**
     * 巡检让路信号：只要有 PENDING/RUNNING 的深度诊断任务，Ollama 就被 r1 占用，
     * 巡检必须停止发 qwen3 请求（单 Ollama + NUM_PARALLEL=1 下两者会互相拖到超时）。
     */
    @Test
    void hasInflightTask_trueForPendingTask() {
        service = newService(mock(ChatClient.class), mock(SnapshotCollector.class));
        assertFalse(service.hasInflightTask(), "初始无任务，不应让路");

        service.submitManual("检查线程阻塞");
        assertTrue(service.hasInflightTask(), "已入队的任务会占用 Ollama，巡检应让路");
    }

    /** 固定结果（每次调用返回同一报告 / 抛同一异常）的伪造客户端 */
    private ChatClient fakeChatClient(List<String> capturedPrompts, String[] reports,
                                      RuntimeException[] failures) {
        Deque<Object> results = new ArrayDeque<>();
        if (failures != null) {
            Collections.addAll(results, failures);
        }
        if (reports != null) {
            Collections.addAll(results, reports);
        }
        return fakeChatClient(capturedPrompts, results);
    }

    /**
     * 伪造 ChatClient fluent 链：prompt()/options()/call() 返回同层代理；
     * user(args) 捕获 Prompt 文本；content() 按序消费 results（String=报告，异常=抛出）。
     */
    private static ChatClient fakeChatClient(List<String> capturedPrompts, Deque<Object> results) {
        FakeChainHandler handler = new FakeChainHandler(capturedPrompts, results);
        return (ChatClient) Proxy.newProxyInstance(
                ChatClient.class.getClassLoader(), new Class<?>[]{ChatClient.class}, handler);
    }

    /** content() 结果哨兵：阻塞 sleep 指定毫秒，模拟模型调用挂死 */
    private record BlockingCall(long sleepMillis) {
    }

    private record FakeChainHandler(List<String> capturedPrompts, Deque<Object> results)
            implements InvocationHandler {

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "toString" -> "fakeChatClient";
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> true;
                };
            }
            if ("user".equals(method.getName()) && args != null && args.length == 1
                    && args[0] instanceof String prompt) {
                capturedPrompts.add(prompt);
            }
            if ("content".equals(method.getName()) && method.getReturnType() == String.class) {
                Object next = results.isEmpty() ? "" : results.pollFirst();
                if (next instanceof BlockingCall(long sleepMillis)) {
                    // 模拟 Ollama HTTP 永久挂死；sleep 响应中断（cancel(true)），不会泄漏成僵尸线程
                    try {
                        Thread.sleep(sleepMillis);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException("挂死调用被中断", ie);
                    }
                    return "woke-up";
                }
                if (next instanceof RuntimeException re) {
                    throw re;
                }
                return next;
            }
            Class<?> rt = method.getReturnType();
            if (rt.isInterface()) {
                return Proxy.newProxyInstance(rt.getClassLoader(), new Class<?>[]{rt}, this);
            }
            return null;
        }
    }
}
