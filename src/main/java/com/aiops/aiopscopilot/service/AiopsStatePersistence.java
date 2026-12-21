package com.aiops.aiopscopilot.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.aiops.aiopscopilot.service.IncidentStore.Incident;
import com.aiops.aiopscopilot.service.IncidentStore.IncidentStatus;
import com.aiops.aiopscopilot.service.diagnosis.DiagnosisTask;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 单用户分支的 AIOps 状态快照持久化：事件、诊断任务与诊断反馈写入 {@code aiops.state-dir}
 * （默认 {@code data/aiops-state}），实例重启后恢复，避免运行态只存在于进程内存。
 * <p>
 * 写入采用临时文件 + 原子替换；持久化失败只记日志，不影响巡检/诊断主链路。
 */
@Component
public class AiopsStatePersistence {

    private static final Logger log = LoggerFactory.getLogger(AiopsStatePersistence.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final Path stateDir;

    public AiopsStatePersistence(@Value("${aiops.state-dir:data/aiops-state}") String stateDir) {
        this.stateDir = Path.of(stateDir.isBlank() ? "data/aiops-state" : stateDir).toAbsolutePath();
    }

    public synchronized List<Incident> loadIncidents() {
        Path file = stateDir.resolve("incidents.json");
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            List<StoredIncident> stored = mapper.readValue(
                    Files.readString(file), new TypeReference<List<StoredIncident>>() {});
            List<Incident> out = new ArrayList<>();
            for (StoredIncident s : stored) {
                if (s == null || s.fingerprint() == null || s.status() == null) {
                    continue;
                }
                try {
                    out.add(new Incident(s.fingerprint(), IncidentStatus.valueOf(s.status()),
                            Instant.parse(s.firstSeen()), Instant.parse(s.lastSeen()),
                            s.consecutiveNormalRounds(), s.severity(), s.summary(),
                            s.rootCause(), s.suggestion()));
                } catch (RuntimeException bad) {
                    log.warn("[AiopsStatePersistence] 跳过损坏的事件记录：{}", bad.toString());
                }
            }
            return out;
        } catch (IOException | RuntimeException e) {
            log.warn("[AiopsStatePersistence] 读取事件快照失败（按空状态启动）：{}", e.toString());
            return List.of();
        }
    }

    public synchronized void saveIncidents(Collection<Incident> incidents) {
        List<StoredIncident> stored = new ArrayList<>();
        for (Incident inc : incidents) {
            stored.add(new StoredIncident(inc.fingerprint(), inc.status().name(),
                    inc.firstSeen().toString(), inc.lastSeen().toString(),
                    inc.consecutiveNormalRounds(), inc.severity(), inc.summary(),
                    inc.rootCause(), inc.suggestion()));
        }
        write("incidents.json", stored);
    }

    public synchronized List<DiagnosisTask> loadDiagnosisTasks() {
        Path file = stateDir.resolve("diagnosis-tasks.json");
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            List<StoredTask> stored = mapper.readValue(
                    Files.readString(file), new TypeReference<List<StoredTask>>() {});
            List<DiagnosisTask> out = new ArrayList<>();
            for (StoredTask s : stored) {
                if (s == null || s.taskId() == null || s.status() == null || s.createdAt() == null) {
                    continue;
                }
                try {
                    out.add(new DiagnosisTask(s.taskId(), s.trigger(), s.fingerprint(),
                            s.snapshot() == null ? Map.of() : s.snapshot(), s.note(),
                            DiagnosisTask.Status.valueOf(s.status()), s.report(), s.error(),
                            Instant.parse(s.createdAt()), parseInstant(s.startedAt()),
                            parseInstant(s.finishedAt()), s.model()));
                } catch (RuntimeException bad) {
                    log.warn("[AiopsStatePersistence] 跳过损坏的诊断任务记录：{}", bad.toString());
                }
            }
            return out;
        } catch (IOException | RuntimeException e) {
            log.warn("[AiopsStatePersistence] 读取诊断任务快照失败（按空状态启动）：{}", e.toString());
            return List.of();
        }
    }

    public synchronized void saveDiagnosisTasks(Collection<DiagnosisTask> tasks) {
        List<StoredTask> stored = new ArrayList<>();
        for (DiagnosisTask t : tasks) {
            stored.add(new StoredTask(t.taskId(), t.trigger(), t.fingerprint(),
                    t.snapshot() == null ? Map.of() : new LinkedHashMap<>(t.snapshot()), t.note(),
                    t.status().name(), t.report(), t.error(), t.createdAt().toString(),
                    t.startedAt() == null ? null : t.startedAt().toString(),
                    t.finishedAt() == null ? null : t.finishedAt().toString(), t.model()));
        }
        write("diagnosis-tasks.json", stored);
    }

    public synchronized List<FeedbackRecord> loadFeedbacks() {
        Path file = stateDir.resolve("feedback.json");
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            return mapper.readValue(Files.readString(file), new TypeReference<List<FeedbackRecord>>() {});
        } catch (IOException | RuntimeException e) {
            log.warn("[AiopsStatePersistence] 读取诊断反馈失败（按空状态启动）：{}", e.toString());
            return List.of();
        }
    }

    public synchronized void saveFeedbacks(Collection<FeedbackRecord> feedbacks) {
        write("feedback.json", List.copyOf(feedbacks));
    }

    /** 一条诊断反馈：用于误报/漏报/根因正确性评估。 */
    public record FeedbackRecord(String taskId, String verdict, String note, String createdAt, String actor) {
    }

    private void write(String filename, Object payload) {
        Path target = stateDir.resolve(filename);
        Path temp = stateDir.resolve(filename + ".tmp");
        try {
            Files.createDirectories(stateDir);
            mapper.writeValue(temp.toFile(), payload);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 清理临时文件失败不掩盖原始写入异常
            }
            log.warn("[AiopsStatePersistence] 写入状态快照失败 {}：{}", filename, e.toString());
        }
    }

    private static Instant parseInstant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }

    private record StoredIncident(String fingerprint, String status, String firstSeen, String lastSeen,
                                  int consecutiveNormalRounds, String severity, String summary,
                                  String rootCause, String suggestion) {
    }

    private record StoredTask(String taskId, String trigger, String fingerprint,
                              Map<String, Object> snapshot, String note, String status,
                              String report, String error, String createdAt, String startedAt,
                              String finishedAt, String model) {
    }
}