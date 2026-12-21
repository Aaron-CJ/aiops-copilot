package com.aiops.aiopscopilot.controller;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.aiops.aiopscopilot.common.result.Result;
import com.aiops.aiopscopilot.common.result.ResultCode;
import com.aiops.aiopscopilot.common.web.RequestLimits;
import com.aiops.aiopscopilot.service.DiagnosisFeedbackService;
import com.aiops.aiopscopilot.service.diagnosis.DiagnosisService;
import com.aiops.aiopscopilot.service.diagnosis.DiagnosisTask;

/**
 * 深度诊断任务接口（白皮书 4.2 的手动触发 + 结果拉取）。
 * <p>
 * POST 立即返回 taskId（r1 推理 1.7-6.6 分钟，不能走同步等待）；
 * GET 轮询拿状态与报告。自动升级由 OpsScheduler 在巡检链路内部提交，不经此接口。
 */
@RestController
@RequestMapping("/api/diagnosis")
public class DiagnosisController {

    private final DiagnosisService diagnosisService;
    private volatile DiagnosisFeedbackService feedbackService;

    public DiagnosisController(DiagnosisService diagnosisService) {
        this.diagnosisService = diagnosisService;
    }

    @Autowired(required = false)
    void setFeedbackService(DiagnosisFeedbackService feedbackService) {
        this.feedbackService = feedbackService;
    }

    /**
     * 手动提交深度诊断：现场采集一份最新快照，可选附带关注点。
     *
     * @param message 运维人员想让深度模型重点分析的问题（可空）
     */
    @PostMapping
    public Result<TaskView> submit(@RequestParam(name = "message", required = false, defaultValue = "") String message) {
        RequestLimits.checkMessage(message);
        DiagnosisTask task = diagnosisService.submitManual(message.isBlank() ? null : message.trim());
        if (task == null) {
            // 队列满，或空闲槽位不足为自动升级保留的份额（手动限流）——语义对调用方一致：稍后再试
            return Result.fail(ResultCode.SERVICE_UNAVAILABLE, "深度诊断队列已满（或为自动升级保留中），请稍后再试");
        }
        return Result.success("深度诊断任务已提交，请用 taskId 轮询结果", TaskView.of(task));
    }

    /** 最近诊断任务列表：按创建时间倒序，包含手动与自动升级任务，limit 由服务端收敛到 1..100 */
    @GetMapping
    public Result<List<TaskView>> recent(@RequestParam(name = "limit", defaultValue = "30") int limit) {
        List<TaskView> views = diagnosisService.recentTasks(limit).stream()
                .map(TaskView::of)
                .toList();
        return Result.success(views);
    }

    /** 轮询任务状态：PENDING/RUNNING 时 report 为空，SUCCEEDED/FAILED 后可读终态 */
    @GetMapping("/{taskId}")
    public Result<TaskView> get(@PathVariable("taskId") String taskId) {
        DiagnosisTask task = diagnosisService.get(taskId);
        if (task == null) {
            return Result.fail(ResultCode.NOT_FOUND, "任务不存在或已被清理（终态任务仅保留最近一批）");
        }
        return Result.success(TaskView.of(task));
    }

    /** 对一条诊断结果提交反馈（正确 / 误报 / 漏报 / 根因不准），形成评估闭环。 */
    @PostMapping("/{taskId}/feedback")
    public Result<AiopsStateFeedback> feedback(@PathVariable("taskId") String taskId,
                                               @RequestBody FeedbackRequest request) {
        if (diagnosisService.get(taskId) == null) {
            return Result.fail(ResultCode.NOT_FOUND, "任务不存在或已被清理");
        }
        DiagnosisFeedbackService service = feedbackService;
        if (service == null) {
            return Result.fail(ResultCode.SERVICE_UNAVAILABLE, "反馈服务未就绪");
        }
        String note = request.note() == null ? "" : request.note().trim();
        RequestLimits.checkMessage(note);
        var saved = service.record(taskId, request.verdict(), note);
        return Result.success(new AiopsStateFeedback(saved.taskId(), saved.verdict(),
                saved.note(), saved.createdAt(), saved.actor()));
    }

    /** 反馈汇总：总数、各结论计数与最近 20 条反馈。 */
    @GetMapping("/feedback/summary")
    public Result<Map<String, Object>> feedbackSummary() {
        DiagnosisFeedbackService service = feedbackService;
        if (service == null) {
            return Result.success(Map.of("total", 0, "byVerdict", Map.of(), "recent", List.of()));
        }
        return Result.success(service.summary());
    }

    public record FeedbackRequest(String verdict, String note) {
    }

    public record AiopsStateFeedback(String taskId, String verdict, String note,
                                     String createdAt, String actor) {
    }

    /** API 视图：时间用 ISO-8601 字符串，避免不同 Jackson 配置下 Instant 序列化不一致 */
    public record TaskView(String taskId, String trigger, String fingerprint, String status,
                           String report, String error, String note,
                           String createdAt, String startedAt, String finishedAt, String model) {

        static TaskView of(DiagnosisTask t) {
            return new TaskView(t.taskId(), t.trigger(), t.fingerprint(), t.status().name(),
                    t.report(), t.error(), t.note(),
                    iso(t.createdAt()), iso(t.startedAt()), iso(t.finishedAt()), t.model());
        }

        private static String iso(Instant instant) {
            return instant == null ? null : instant.toString();
        }
    }
}
