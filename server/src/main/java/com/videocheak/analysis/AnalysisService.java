package com.videocheak.analysis;

import com.videocheak.common.Api;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import com.videocheak.review.ReviewTaskMapper;
import com.videocheak.review.ReviewTaskRow;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AnalysisService {
    private static final Set<String> TYPES = Set.of("CONTACT", "OFF_PLATFORM_CTA",
            "EXTERNAL_CHANNEL", "OFFLINE_ADDRESS", "MARKETING_PROMISE", "CODE");

    private final AnalysisMapper mapper;
    private final ReviewTaskMapper reviewTasks;
    private final VideoMapper videos;
    private final MediaStorage storage;
    private final AdEvidenceProcessor processor;
    private final TransactionTemplate transactions;
    private final String analysisVersion;

    public AnalysisService(AnalysisMapper mapper, ReviewTaskMapper reviewTasks,
                           VideoMapper videos, MediaStorage storage,
                           AdEvidenceProcessor processor,
                           TransactionTemplate transactions,
                           @Value("${app.analysis.version:v1}") String analysisVersion) {
        this.mapper = mapper;
        this.reviewTasks = reviewTasks;
        this.videos = videos;
        this.storage = storage;
        this.processor = processor;
        this.transactions = transactions;
        this.analysisVersion = analysisVersion;
    }

    public void run(long reviewTaskId, String token) throws Exception {
        ReviewTaskRow task = activeTask(reviewTaskId, token);
        VideoRow video = videos.selectById(task.videoId);
        if (video == null || !"PENDING_REVIEW".equals(video.status)
                || !task.videoVersion.equals(video.version)) {
            throw new StaleAnalysisException();
        }
        AnalysisTaskRow analysis = transactions.execute(status -> prepare(task));
        if (analysis == null) {
            throw new IllegalStateException("Analysis task not created");
        }
        List<Group> groups = new ArrayList<>();
        try {
            AdEvidenceProcessor.Result result = processor.process(video);
            boolean anyCovered = result.coverage().stream().anyMatch(c ->
                    "COMPLETE".equals(c.visualStatus())
                            || "COMPLETE".equals(c.audioStatus()));
            if (!anyCovered) {
                String failure = result.coverage().stream()
                        .map(AdEvidenceProcessor.Coverage::failureCode)
                        .filter(code -> code != null).findFirst()
                        .orElse("MEDIA_DECODE_FAILED");
                throw new AnalysisFailureException(failure);
            }
            groups = group(result.hits());
            saveArtifacts(analysis.id, task.generation, task.attempts, groups);
            List<Group> completedGroups = groups;
            List<String> oldKeys = transactions.execute(status -> save(
                    task, token, analysis.id, result.coverage(),
                    result.contexts(), completedGroups));
            if (oldKeys != null) {
                for (String key : oldKeys) {
                    try { storage.delete(key); }
                    catch (Exception ignored) { }
                }
            }
        } catch (Exception error) {
            cleanupArtifacts(groups);
            transactions.executeWithoutResult(status -> mapper.finish(
                    analysis.id, task.generation, task.attempts, "FAILED", 0,
                    "PARTIAL", failureCode(error)));
            throw error;
        }
    }

    private ReviewTaskRow activeTask(long id, String token) {
        ReviewTaskRow task = reviewTasks.byId(id);
        if (task == null || !"RUNNING".equals(task.status)
                || !"AD_EVIDENCE".equals(task.currentStage)
                || !token.equals(task.executionToken)) {
            throw new StaleAnalysisException();
        }
        return task;
    }

    private AnalysisTaskRow prepare(ReviewTaskRow task) {
        AnalysisTaskRow row = mapper.byReviewTask(task.id,
                task.videoVersion, analysisVersion);
        if (row == null) {
            row = new AnalysisTaskRow();
            row.taskId = task.id;
            row.videoId = task.videoId;
            row.videoVersion = task.videoVersion;
            row.generation = task.generation;
            row.executionAttempt = task.attempts;
            row.analysisVersion = analysisVersion;
            mapper.create(row);
        } else {
            if (mapper.restart(row.id, task.generation, task.attempts) != 1) {
                throw new StaleAnalysisException();
            }
        }
        return row;
    }

    private void saveArtifacts(long analysisId, int generation, int attempt,
                               List<Group> groups) {
        int ordinal = 0;
        for (Group group : groups) {
            for (AdEvidenceProcessor.Hit hit : group.evidence) {
                if (hit.image() == null) {
                    continue;
                }
                String key = "evidence/" + analysisId + "/g" + generation
                        + "/a" + attempt + "/" + ordinal++ + ".jpg";
                storage.putEvidence(key, hit.image(), "image/jpeg");
                group.keys.put(hit, key);
            }
        }
    }

    private void cleanupArtifacts(List<Group> groups) {
        for (Group group : groups) {
            for (String key : group.keys.values()) {
                try {
                    storage.delete(key);
                } catch (Exception ignored) {
                    // A later orphan-object sweep can remove an unavailable object.
                }
            }
        }
    }

    private List<String> save(ReviewTaskRow task, String token, long analysisId,
                      List<AdEvidenceProcessor.Coverage> coverage,
                      List<AdEvidenceProcessor.Context> contexts,
                      List<Group> groups) {
        activeTask(task.id, token);
        VideoRow video = videos.selectById(task.videoId);
        if (video == null || !task.videoVersion.equals(video.version)
                || !"PENDING_REVIEW".equals(video.status)) {
            throw new StaleAnalysisException();
        }
        List<String> oldKeys = mapper.evidenceKeys(analysisId);
        mapper.clearLinks(analysisId);
        mapper.clearCandidates(analysisId);
        mapper.clearEvidence(analysisId);
        mapper.clearCoverage(analysisId);
        mapper.clearContext(analysisId);

        boolean complete = true;
        String firstFailure = null;
        for (AdEvidenceProcessor.Coverage item : coverage) {
            CoverageRow row = new CoverageRow();
            row.analysisTaskId = analysisId;
            row.startMs = item.startMs();
            row.endMs = item.endMs();
            row.visualStatus = item.visualStatus();
            row.audioStatus = item.audioStatus();
            row.codeStatus = item.codeStatus();
            row.failureCode = item.failureCode();
            mapper.addCoverage(row);
            if (item.failureCode() != null) {
                complete = false;
                if (firstFailure == null) firstFailure = item.failureCode();
            }
        }

        for (AdEvidenceProcessor.Context item : contexts) {
            ContextRow row = new ContextRow();
            row.analysisTaskId = analysisId;
            row.source = item.source();
            row.startMs = item.startMs();
            row.endMs = item.endMs();
            row.rawText = item.rawText();
            row.normalizedText = item.normalizedText();
            row.recognitionConfidence = item.confidence();
            row.modelVersion = item.modelVersion();
            if (item.box() != null) {
                row.boxX = item.box()[0];
                row.boxY = item.box()[1];
                row.boxWidth = item.box()[2];
                row.boxHeight = item.box()[3];
            }
            mapper.addContext(row);
        }

        for (Group group : groups) {
            CandidateRow candidate = new CandidateRow();
            candidate.analysisTaskId = analysisId;
            candidate.types = String.join(",", group.types);
            candidate.startMs = group.start;
            candidate.endMs = group.end;
            candidate.occurrences = group.occurrences;
            candidate.contextStartMs = Math.max(0, group.start - 15_000);
            candidate.contextEndMs = Math.min(video.durationMs, group.end + 15_000);
            mapper.addCandidate(candidate);
            for (AdEvidenceProcessor.Hit hit : group.evidence) {
                EvidenceRow evidence = new EvidenceRow();
                evidence.analysisTaskId = analysisId;
                evidence.source = hit.source();
                evidence.startMs = hit.startMs();
                evidence.endMs = hit.endMs();
                evidence.rawText = hit.rawText();
                evidence.normalizedText = hit.normalizedText();
                evidence.objectKey = group.keys.get(hit);
                evidence.recognitionConfidence = hit.confidence();
                evidence.modelVersion = hit.modelVersion();
                if (hit.box() != null) {
                    evidence.boxX = hit.box()[0];
                    evidence.boxY = hit.box()[1];
                    evidence.boxWidth = hit.box()[2];
                    evidence.boxHeight = hit.box()[3];
                }
                mapper.addEvidence(evidence);
                mapper.link(candidate.id, evidence.id);
            }
        }
        mapper.finish(analysisId, task.generation, task.attempts,
                complete ? "COMPLETED" : "PARTIAL",
                groups.size(), complete ? "COMPLETE" : "PARTIAL", firstFailure);
        mapper.contextStatus(analysisId,
                complete ? "COMPLETE" : "PARTIAL");
        return oldKeys;
    }

    static List<Group> group(List<AdEvidenceProcessor.Hit> hits) {
        List<Group> groups = new ArrayList<>();
        hits.stream().sorted((a, b) -> Long.compare(a.startMs(), b.startMs()))
                .forEach(hit -> {
                    Group last = groups.isEmpty() ? null : groups.getLast();
                    boolean differentEvent = last != null
                            && hit.startMs() - last.end > 2_000
                            && java.util.Collections.disjoint(
                                    last.types, hit.types());
                    if (last == null || hit.startMs() - last.end > 5_000
                            || hit.startMs() - last.start > 30_000
                            || differentEvent) {
                        last = new Group(hit.startMs(), hit.endMs());
                        groups.add(last);
                    }
                    last.end = Math.max(last.end, hit.endMs());
                    last.occurrences++;
                    last.types.addAll(hit.types());
                    boolean duplicate = last.evidence.stream().anyMatch(old ->
                            old.source().equals(hit.source())
                                    && old.normalizedText().equals(hit.normalizedText()));
                    if (!duplicate) last.evidence.add(hit);
                });
        return groups;
    }

    public Map<String, Object> task(long id) {
        AnalysisTaskRow row = requireTask(id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("analysisTaskId", String.valueOf(row.id));
        data.put("taskId", String.valueOf(row.taskId));
        data.put("videoId", String.valueOf(row.videoId));
        data.put("videoVersion", row.videoVersion);
        data.put("analysisVersion", row.analysisVersion);
        data.put("status", row.status);
        data.put("candidateCount", row.candidateCount);
        data.put("coverageStatus", row.coverageStatus);
        data.put("contextStatus", row.contextStatus);
        data.put("failureCode", row.failureCode);
        data.put("createdAt", row.createdAt);
        data.put("startedAt", row.startedAt);
        data.put("completedAt", row.completedAt);
        return data;
    }

    public Map<String, Object> candidates(long id, int page, int size, String type) {
        requireTask(id);
        if (page < 1 || page > 10000 || size < 1 || size > 100
                || (type != null && !TYPES.contains(type))) {
            throw Api.bad("VALIDATION_FAILED", "查询参数无效");
        }
        List<Map<String, Object>> items = mapper.candidates(id, type,
                (page - 1) * size, size).stream().map(this::candidateMap).toList();
        return Map.of("items", items, "page", page, "pageSize", size,
                "total", mapper.candidateCount(id, type));
    }

    public Map<String, Object> candidate(long id, long candidateId) {
        requireTask(id);
        CandidateRow row = mapper.candidate(id, candidateId);
        if (row == null) throw missing("CANDIDATE_NOT_FOUND");
        Map<String, Object> data = candidateMap(row);
        List<Map<String, Object>> evidence = mapper.candidateEvidence(candidateId)
                .stream().map(this::evidenceMap).toList();
        data.put("evidence", evidence);
        data.put("evidenceIds", evidence.stream()
                .map(item -> item.get("evidenceId")).toList());
        return data;
    }

    public Map<String, Object> coverage(long id) {
        AnalysisTaskRow task = requireTask(id);
        return Map.of("status", task.coverageStatus,
                "intervals", mapper.coverage(id));
    }

    public Map<String, Object> context(long id, long startMs, long endMs) {
        AnalysisTaskRow task = requireTask(id);
        VideoRow video = videos.selectById(task.videoId);
        if (startMs < 0 || endMs <= startMs || endMs > video.durationMs
                || endMs - startMs > 60_000) {
            throw Api.bad("VALIDATION_FAILED", "时间范围无效");
        }
        if (!List.of("COMPLETED", "PARTIAL").contains(task.status)) {
            throw Api.conflict("CONTEXT_NOT_READY", "分析尚未结束");
        }
        List<ContextRow> rows = mapper.context(id, startMs, endMs, 201);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("startMs", startMs);
        data.put("endMs", endMs);
        data.put("status", task.contextStatus);
        data.put("truncated", rows.size() > 200);
        data.put("items", rows.stream().limit(200)
                .map(this::contextMap).toList());
        return data;
    }

    public AdEvidenceProcessor.WindowInspection inspectWindow(
            long analysisId, long candidateId, long startMs, long endMs)
            throws IOException, InterruptedException {
        AnalysisTaskRow task = requireTask(analysisId);
        CandidateRow candidate = mapper.candidate(analysisId, candidateId);
        if (candidate == null) {
            throw missing("CANDIDATE_NOT_FOUND");
        }
        VideoRow video = videos.selectById(task.videoId);
        if (!task.videoVersion.equals(video.version)
                || !"PENDING_REVIEW".equals(video.status)) {
            throw Api.conflict("ANALYSIS_VERSION_CONFLICT",
                    "视频版本已变化");
        }
        if (!List.of("COMPLETED", "PARTIAL").contains(task.status)
                || startMs < candidate.contextStartMs
                || endMs > candidate.contextEndMs
                || endMs <= startMs || endMs - startMs > 30_000) {
            throw Api.bad("VALIDATION_FAILED", "补查范围无效");
        }
        return processor.inspectWindow(video, startMs, endMs);
    }

    public List<Map<String, Object>> unprocessedRanges(long taskId,
                                                        int videoVersion,
                                                        long durationMs) {
        AnalysisTaskRow row = mapper.latestByTask(taskId, videoVersion);
        if (row == null || !List.of("COMPLETED", "PARTIAL")
                .contains(row.status)) {
            return List.of(Map.of("startMs", 0L, "endMs", durationMs,
                    "reason", "CONTENT_DETECTION_NOT_COMPLETED"));
        }
        return mapper.coverage(row.id).stream()
                .filter(item -> "FAILED".equals(item.visualStatus)
                        || "FAILED".equals(item.audioStatus)
                        || "FAILED".equals(item.codeStatus))
                .map(item -> Map.<String, Object>of(
                        "startMs", item.startMs,
                        "endMs", item.endMs,
                        "reason", item.failureCode == null
                                ? "ANALYSIS_INCOMPLETE" : item.failureCode))
                .toList();
    }

    public String analysisId(long taskId, int videoVersion) {
        AnalysisTaskRow row = mapper.latestByTask(taskId, videoVersion);
        return row == null ? null : String.valueOf(row.id);
    }

    public Map<String, Object> evidenceUrl(long id, long evidenceId) {
        requireTask(id);
        EvidenceRow row = mapper.evidence(id, evidenceId);
        if (row == null) throw missing("EVIDENCE_NOT_FOUND");
        if (row.objectKey == null && "ASR".equals(row.source)) {
            throw missing("EVIDENCE_NOT_FOUND");
        }
        if (row.objectKey == null) {
            throw new Api.Problem(HttpStatus.GONE, "EVIDENCE_EXPIRED", "证据已过期");
        }
        if (!storage.exists(row.objectKey)) {
            throw new Api.Problem(HttpStatus.GONE, "EVIDENCE_EXPIRED", "证据已过期");
        }
        return Map.of("url", storage.readUrl(row.objectKey),
                "expiresAt", Instant.now().plusSeconds(600),
                "contentType", "image/jpeg");
    }

    public byte[] evidenceImage(long id, long evidenceId) {
        requireTask(id);
        EvidenceRow row = mapper.evidence(id, evidenceId);
        if (row == null || row.objectKey == null) {
            throw missing("EVIDENCE_NOT_FOUND");
        }
        return storage.readEvidence(row.objectKey, 1_000_000);
    }

    public boolean hasEvidence(long analysisId, long evidenceId) {
        return mapper.evidence(analysisId, evidenceId) != null;
    }

    private AnalysisTaskRow requireTask(long id) {
        AnalysisTaskRow row = mapper.byId(id);
        if (row == null || id < 1) throw missing("ANALYSIS_TASK_NOT_FOUND");
        VideoRow video = videos.selectById(row.videoId);
        if (video == null || "DELETED".equals(video.status)) {
            throw missing("ANALYSIS_TASK_NOT_FOUND");
        }
        return row;
    }

    private static Api.Problem missing(String code) {
        return new Api.Problem(HttpStatus.NOT_FOUND, code, "资源不存在");
    }

    private Map<String, Object> candidateMap(CandidateRow row) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("candidateId", String.valueOf(row.id));
        data.put("types", Arrays.asList(row.types.split(",")));
        data.put("startMs", row.startMs);
        data.put("endMs", row.endMs);
        data.put("occurrences", row.occurrences);
        data.put("contextStartMs", row.contextStartMs);
        data.put("contextEndMs", row.contextEndMs);
        data.put("evidenceIds", mapper.candidateEvidence(row.id).stream()
                .map(evidence -> String.valueOf(evidence.id)).toList());
        return data;
    }

    private Map<String, Object> evidenceMap(EvidenceRow row) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("evidenceId", String.valueOf(row.id));
        data.put("source", row.source);
        data.put("startMs", row.startMs);
        data.put("endMs", row.endMs);
        data.put("rawText", row.rawText);
        data.put("normalizedText", row.normalizedText);
        data.put("boundingBox", row.boxX == null ? null : Map.of(
                "x", row.boxX, "y", row.boxY,
                "width", row.boxWidth, "height", row.boxHeight));
        data.put("artifactAvailable", row.objectKey != null);
        data.put("recognitionConfidence", row.recognitionConfidence);
        data.put("modelVersion", row.modelVersion);
        return data;
    }

    private Map<String, Object> contextMap(ContextRow row) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("contextId", String.valueOf(row.id));
        data.put("source", row.source);
        data.put("startMs", row.startMs);
        data.put("endMs", row.endMs);
        data.put("rawText", row.rawText);
        data.put("normalizedText", row.normalizedText);
        data.put("boundingBox", row.boxX == null ? null : Map.of(
                "x", row.boxX, "y", row.boxY,
                "width", row.boxWidth, "height", row.boxHeight));
        data.put("recognitionConfidence", row.recognitionConfidence);
        data.put("modelVersion", row.modelVersion);
        return data;
    }

    private static String failureCode(Exception error) {
        return error instanceof AnalysisFailureException known
                ? known.code : error instanceof IOException
                ? "MEDIA_PROCESSOR_UNAVAILABLE" : "DEPENDENCY_UNAVAILABLE";
    }

    static final class Group {
        long start;
        long end;
        int occurrences;
        final Set<String> types = new LinkedHashSet<>();
        final List<AdEvidenceProcessor.Hit> evidence = new ArrayList<>();
        final Map<AdEvidenceProcessor.Hit, String> keys = new LinkedHashMap<>();
        Group(long start, long end) { this.start = start; this.end = end; }
    }

    public static class StaleAnalysisException extends RuntimeException { }
    public static class AnalysisFailureException extends RuntimeException {
        public final String code;
        public AnalysisFailureException(String code) { this.code = code; }
    }
}
