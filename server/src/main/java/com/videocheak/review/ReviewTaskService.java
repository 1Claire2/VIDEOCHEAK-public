package com.videocheak.review;

import com.videocheak.common.Api;
import com.videocheak.analysis.AnalysisService;
import com.videocheak.media.MediaProbe;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReviewTaskService {
    private final ReviewTaskMapper tasks;
    private final ReviewStageMapper stages;
    private final ReviewEventMapper events;
    private final ReviewActionMapper actions;
    private final VideoMapper videos;
    private final MediaStorage storage;
    private final MediaProbe probe;
    private final String ruleVersion;
    private final int maxAttempts;
    private final int leaseSeconds;
    private AnalysisService analysis;
    private com.videocheak.agent.AgentReviewService agent;
    private com.videocheak.human.HumanReviewService human;

    @org.springframework.beans.factory.annotation.Autowired
    public void setAnalysis(AnalysisService analysis) {
        this.analysis = analysis;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void setAgent(com.videocheak.agent.AgentReviewService agent) {
        this.agent = agent;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void setHuman(com.videocheak.human.HumanReviewService human) {
        this.human = human;
    }

    public ReviewTaskService(
            ReviewTaskMapper tasks, ReviewStageMapper stages, ReviewEventMapper events,
            ReviewActionMapper actions, VideoMapper videos, MediaStorage storage,
            MediaProbe probe, @Value("${app.review.rule-version}") String ruleVersion,
            @Value("${app.review.max-attempts}") int maxAttempts,
            @Value("${app.review.lease-seconds}") int leaseSeconds) {
        this.tasks = tasks;
        this.stages = stages;
        this.events = events;
        this.actions = actions;
        this.videos = videos;
        this.storage = storage;
        this.probe = probe;
        this.ruleVersion = ruleVersion;
        this.maxAttempts = maxAttempts;
        this.leaseSeconds = leaseSeconds;
        if (maxAttempts < 1 || leaseSeconds < 120) {
            throw new IllegalArgumentException("Invalid review task configuration");
        }
    }

    @Transactional
    public void onVideoReady(long videoId) {
        VideoRow video = videos.selectById(videoId);
        if (video == null || !"PENDING_REVIEW".equals(video.status)) {
            return;
        }
        if (tasks.byVideo(videoId) != null) {
            return;
        }

        ReviewTaskRow task = new ReviewTaskRow();
        task.videoId = videoId;
        task.videoVersion = video.version;
        task.reviewRound = 1;
        task.ruleVersion = ruleVersion;
        task.status = "QUEUED";
        task.currentStage = "MEDIA_CHECK";
        task.attempts = 0;
        task.maxAttempts = maxAttempts;
        task.generation = 0;
        task.version = 0;
        task.createdAt = Instant.now();
        task.updatedAt = task.createdAt;
        tasks.insert(task);
        stages.add(task.id);
        stages.addEvidence(task.id);
        stages.addAgent(task.id);
        queueRun(task);
    }

    private void queueRun(ReviewTaskRow task) {
        String key = "TASK_RUN:" + task.id + ":" + task.generation + ":" + task.attempts;
        events.add(key, "TASK_RUN", task.videoId, task.id,
                task.generation, task.attempts);
    }

    @Transactional
    public String claim(long taskId, int generation, int expectedAttempts) {
        String token = UUID.randomUUID().toString();
        int changed = tasks.claim(taskId, generation, expectedAttempts, token,
                Instant.now().plusSeconds(leaseSeconds));
        if (changed == 0) {
            return null;
        }
        ReviewTaskRow claimed = tasks.byId(taskId);
        stages.running(taskId, claimed.currentStage);
        return token;
    }

    public void checkMedia(long taskId, String token) throws Exception {
        ReviewTaskRow task = tasks.byId(taskId);
        if (task == null || !token.equals(task.executionToken)) {
            return;
        }
        VideoRow video = videos.selectById(task.videoId);
        if (video == null || !"PENDING_REVIEW".equals(video.status)
                || !video.version.equals(task.videoVersion)) {
            throw new StaleVideoException();
        }
        if (storage.size(video.objectKey) != video.sizeBytes) {
            throw new MediaProbe.InvalidMediaException();
        }
        MediaProbe.Metadata metadata = probe.probe(storage.readUrl(video.objectKey));
        if (metadata.durationMs() != video.durationMs
                || !metadata.videoCodec().equals(video.videoCodec)) {
            throw new MediaProbe.InvalidMediaException();
        }
    }

    @Transactional
    public void succeed(long taskId, String token) {
        ReviewTaskRow task = tasks.byId(taskId);
        if (task == null || !token.equals(task.executionToken)) {
            return;
        }
        if ("MEDIA_CHECK".equals(task.currentStage)) {
            if (tasks.advanceToEvidence(taskId, token) == 1) {
                stages.finish(taskId, "MEDIA_CHECK", "SUCCEEDED", null);
                actions.add(taskId, null, "SUCCEEDED", "MEDIA_CHECK");
                queueRun(tasks.byId(taskId));
            }
            return;
        }
        if ("AD_EVIDENCE".equals(task.currentStage)) {
            if (tasks.advanceToAgent(taskId, token) == 1) {
                stages.finish(taskId, "AD_EVIDENCE", "SUCCEEDED", null);
                actions.add(taskId, null, "SUCCEEDED", "AD_EVIDENCE");
                queueRun(tasks.byId(taskId));
            }
            return;
        }
        if (tasks.succeed(taskId, token) == 1) {
            stages.finish(taskId, task.currentStage, "SUCCEEDED", null);
            actions.add(taskId, null, "SUCCEEDED", task.currentStage);
            human.ensureCase(tasks.byId(taskId));
        }
    }

    @Transactional
    public void fail(long taskId, String token, String code) {
        failInternal(taskId, token, code, false);
    }

    @Transactional
    public void timeoutExpired(long taskId, String token) {
        failInternal(taskId, token, "WORKER_TIMEOUT", true);
    }

    private void failInternal(long taskId, String token, String code,
                              boolean requireExpiredLease) {
        ReviewTaskRow task = tasks.byId(taskId);
        if (task == null || !token.equals(task.executionToken)) {
            return;
        }
        String nextStatus = task.attempts >= task.maxAttempts ? "FAILED" : "RETRY_WAIT";
        Instant nextRun = "FAILED".equals(nextStatus) ? null
                : Instant.now().plus(Duration.ofMinutes(task.attempts == 1 ? 1 : 5));
        int changed = requireExpiredLease
                ? tasks.failExpired(taskId, token, nextStatus, code, nextRun)
                : tasks.fail(taskId, token, nextStatus, code, nextRun);
        if (changed == 1) {
            stages.finish(taskId, task.currentStage, nextStatus, code);
            actions.add(taskId, null, nextStatus, code);
            if ("FAILED".equals(nextStatus)) {
                events.add("TASK_FAILED:" + task.id + ":" + task.generation,
                        "TASK_FAILED", task.videoId, task.id,
                        task.generation, task.attempts);
                human.ensureCase(tasks.byId(taskId));
            }
        }
    }

    @Transactional
    public void cancel(long taskId) {
        if (tasks.cancel(taskId) == 1) {
            ReviewTaskRow task = tasks.byId(taskId);
            stages.finish(taskId, task.currentStage, "CANCELLED", "VIDEO_DELETED");
            actions.add(taskId, null, "CANCELLED", "VIDEO_DELETED");
        }
    }

    @Transactional
    public void requeue(ReviewTaskRow task) {
        if (tasks.requeue(task.id, task.status, task.generation) == 1) {
            stages.requeue(task.id, task.currentStage);
            ReviewTaskRow current = tasks.byId(task.id);
            queueRun(current);
        }
    }

    @Transactional
    public Map<String, Object> manualRetry(long taskId, int version, String reason, long actorId) {
        if (reason == null || reason.trim().isEmpty() || reason.trim().length() > 200 || version < 0) {
            throw Api.bad("VALIDATION_FAILED", "重试参数无效");
        }
        ReviewTaskRow task = task(taskId);
        if (task.version != version) {
            throw Api.conflict("VERSION_CONFLICT", "任务版本已变化");
        }
        VideoRow video = videos.selectById(task.videoId);
        if (video == null || !"PENDING_REVIEW".equals(video.status)) {
            throw Api.conflict("TASK_STATE_CONFLICT", "视频已不可处理");
        }
        if (tasks.manualRetry(taskId, version) != 1) {
            throw Api.conflict("TASK_STATE_CONFLICT", "任务当前不可重试");
        }
        stages.requeue(taskId, task.currentStage);
        actions.add(taskId, actorId, "MANUAL_RETRY", reason.trim());
        ReviewTaskRow updated = tasks.byId(taskId);
        queueRun(updated);
        return summary(updated);
    }

    public ReviewTaskRow task(long id) {
        ReviewTaskRow task = tasks.byId(id);
        if (task == null) {
            throw new Api.Problem(HttpStatus.NOT_FOUND, "TASK_NOT_FOUND", "任务不存在");
        }
        return task;
    }

    public Map<String, Object> byVideo(long videoId, long ownerId) {
        VideoRow video = videos.owned(videoId, ownerId);
        if (video == null) {
            throw new Api.Problem(HttpStatus.NOT_FOUND, "VIDEO_NOT_FOUND", "视频不存在");
        }
        ReviewTaskRow task = tasks.byVideo(videoId);
        if (task == null) {
            return Map.of("videoId", String.valueOf(videoId), "status", "CREATING");
        }
        return summary(task);
    }

    public Map<String, Object> page(int page, int size, String status, Long videoId) {
        if (page < 1 || page > 10000 || size < 1 || size > 100
                || (status != null && !List.of("QUEUED", "RUNNING", "RETRY_WAIT",
                        "SUCCEEDED", "FAILED", "CANCELLED").contains(status))
                || (videoId != null && videoId < 1)) {
            throw Api.bad("VALIDATION_FAILED", "查询参数无效");
        }
        return Map.of(
                "items", tasks.page(status, videoId, (page - 1) * size, size)
                        .stream().map(this::summary).toList(),
                "page", page,
                "pageSize", size,
                "total", tasks.count(status, videoId));
    }

    public Map<String, Object> summary(ReviewTaskRow task) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", String.valueOf(task.id));
        data.put("videoId", String.valueOf(task.videoId));
        data.put("videoVersion", task.videoVersion);
        data.put("reviewRound", task.reviewRound);
        data.put("ruleVersion", task.ruleVersion);
        data.put("status", task.status);
        data.put("currentStage", task.currentStage);
        data.put("attempts", task.attempts);
        data.put("maxAttempts", task.maxAttempts);
        data.put("failureCode", task.failureCode);
        data.put("version", task.version);
        data.put("createdAt", task.createdAt);
        data.put("updatedAt", task.updatedAt);
        return data;
    }

    public Map<String, Object> detail(long taskId) {
        ReviewTaskRow task = task(taskId);
        VideoRow video = videos.selectById(task.videoId);
        if (video == null || "DELETED".equals(video.status)) {
            throw new Api.Problem(HttpStatus.NOT_FOUND, "TASK_NOT_FOUND", "任务不存在");
        }
        Map<String, Object> data = new LinkedHashMap<>(summary(task));
        data.put("stages", stages.list(taskId));
        data.put("nextRunAt", task.nextRunAt);
        data.put("leaseUntil", task.leaseUntil);
        data.put("analysisTaskId", analysis == null ? null
                : analysis.analysisId(task.id, task.videoVersion));
        data.put("agentReviewId", agent == null ? null
                : agent.reviewId(task.id));
        data.put("unprocessedRanges", analysis == null
                ? List.of(Map.of("startMs", 0, "endMs", video.durationMs,
                        "reason", "CONTENT_DETECTION_NOT_COMPLETED"))
                : analysis.unprocessedRanges(task.id, task.videoVersion,
                        video.durationMs));
        return data;
    }

    public int leaseSeconds() {
        return leaseSeconds;
    }

    public boolean renew(long taskId, String token) {
        return tasks.renew(taskId, token, Instant.now().plusSeconds(leaseSeconds)) == 1;
    }

    public static class StaleVideoException extends RuntimeException { }
}
