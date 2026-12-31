package com.videocheak.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.analysis.AnalysisService;
import com.videocheak.analysis.AdEvidenceProcessor;
import com.videocheak.common.Api;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import com.videocheak.review.ReviewTaskMapper;
import com.videocheak.review.ReviewTaskRow;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
public class AgentReviewService {
    private static final Logger log = LoggerFactory.getLogger(AgentReviewService.class);
    private static final Set<String> RESULTS = Set.of("VIOLATION", "ALLOW",
            "REVIEW_REQUIRED", "ANALYSIS_INCOMPLETE");
    private static final Set<String> RULES = Set.of("AD_CONTACT", "AD_CTA",
            "AD_EXTERNAL_CHANNEL", "AD_OFFLINE", "AD_MARKETING",
            "EX_SCENE", "EX_ANTIFRAUD", "EX_PUBLIC_SERVICE");
    private static final Pattern OUTBOUND_AUDIENCE = Pattern.compile(
            "您|你|大家|观众|用户|朋友们");
    private static final Pattern OUTBOUND_ACTION = Pattern.compile(
            "上传|提交|发送|下载|注册|访问|前往|打开|进入|点击|关注|扫码");
    private static final Pattern OUTBOUND_DESTINATION = Pattern.compile(
            "网站|官网|网址|网页|应用程序|手机应用|客户端|app"
                    + "|(?<![a-z0-9@-])(?:[a-z0-9-]+\\.)+[a-z]{2,}"
                    + "(?![a-z0-9-])");
    private static final Pattern OCR_DIRECT_INVITE = Pattern.compile(
            "请|立即|马上|赶快|快去|点击|扫码|欢迎|下载");
    private static final Pattern OUTBOUND_NEGATION = Pattern.compile(
            "不要|请勿|禁止|切勿|谨防|防范诈骗|诈骗示例|反诈");

    private final AgentReviewMapper mapper;
    private final ReviewTaskMapper tasks;
    private final VideoMapper videos;
    private final AnalysisService analysis;
    private final AgentModelClient model;
    private final MediaStorage storage;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final String agentVersion;
    private final int batchSize;
    private final int maxCandidates;

    public AgentReviewService(AgentReviewMapper mapper, ReviewTaskMapper tasks,
            VideoMapper videos, AnalysisService analysis, AgentModelClient model,
            MediaStorage storage,
            ObjectMapper json, TransactionTemplate transactions,
            @Value("${app.agent.version:v2}") String agentVersion,
            @Value("${app.agent.batch-size:10}") int batchSize,
            @Value("${app.agent.max-candidates:300}") int maxCandidates) {
        if (batchSize < 1 || batchSize > 100
                || maxCandidates < 1 || maxCandidates > 1_000) {
            throw new IllegalArgumentException("Invalid Agent candidate limits");
        }
        this.mapper = mapper;
        this.tasks = tasks;
        this.videos = videos;
        this.analysis = analysis;
        this.model = model;
        this.storage = storage;
        this.json = json;
        this.transactions = transactions;
        this.agentVersion = agentVersion;
        this.batchSize = batchSize;
        this.maxCandidates = maxCandidates;
    }

    public void run(long taskId, String token) throws Exception {
        ReviewTaskRow task = active(taskId, token);
        VideoRow video = videos.selectById(task.videoId);
        if (video == null || !"PENDING_REVIEW".equals(video.status)
                || !task.videoVersion.equals(video.version)) {
            throw new com.videocheak.review.ReviewTaskService.StaleVideoException();
        }
        if (!"v1".equals(task.ruleVersion)) {
            throw new AgentFailureException("POLICY_VERSION_UNSUPPORTED");
        }
        String analysisIdText = analysis.analysisId(task.id, task.videoVersion);
        if (analysisIdText == null) {
            throw new AgentFailureException("ANALYSIS_NOT_READY");
        }
        long analysisId = Long.parseLong(analysisIdText);
        Map<String, Object> analysisTask = analysis.task(analysisId);
        if (!Set.of("COMPLETED", "PARTIAL").contains(analysisTask.get("status"))) {
            throw new AgentFailureException("ANALYSIS_NOT_READY");
        }
        Map<String, Object> coverage = analysis.coverage(analysisId);
        AgentReviewRow review = transactions.execute(status ->
                prepare(task, analysisId, analysisTask, coverage));
        if (review == null) throw new AgentFailureException("RESULT_STORE_FAILED");

        try {
            List<Map<String, Object>> ranges = new ArrayList<>(
                    analysis.unprocessedRanges(task.id, task.videoVersion,
                            video.durationMs));
            long total = (long) analysis.candidates(analysisId, 1, 1, null)
                    .get("total");
            int target = (int) Math.min(total, maxCandidates);
            int visited = 0;
            for (int page = 1; visited < target; page++) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> candidates =
                        (List<Map<String, Object>>) analysis.candidates(
                                analysisId, page, batchSize, null).get("items");
                if (candidates.isEmpty()) break;
                for (Map<String, Object> item : candidates) {
                    if (visited >= target) break;
                    int step = ++visited;
                    long candidateId = Long.parseLong((String) item.get("candidateId"));
                    if (mapper.assessment(review.id, candidateId) != null) {
                        continue;
                    }
                    Map<String, Object> candidate = analysis.candidate(
                            analysisId, candidateId);
                    AgentAssessmentRow assessment = assess(review.id, analysisId,
                            candidate, step, token);
                    transactions.executeWithoutResult(status -> {
                        active(task.id, token);
                        mapper.addAssessment(assessment);
                        long count = mapper.assessmentCount(review.id, null);
                        if (mapper.updateProgress(review.id, task.generation,
                                task.attempts, count) != 1) {
                            throw new StaleAgentException();
                        }
                    });
                }
                log.info("Agent candidate batch review={} visited={} total={} saved={}",
                        review.id, visited, total,
                        mapper.assessmentCount(review.id, null));
            }
            if (visited < target) {
                ranges.add(Map.of("startMs", 0, "endMs", video.durationMs,
                        "reason", "AGENT_CANDIDATE_PAGE_INCOMPLETE"));
            }
            if (total > maxCandidates) {
                ranges.add(Map.of("startMs", 0, "endMs", video.durationMs,
                        "reason", "AGENT_CANDIDATE_BUDGET_EXCEEDED"));
            }
            List<AgentAssessmentRow> assessments = mapper.allAssessments(review.id);
            if (assessments.size() < visited && ranges.isEmpty()) {
                ranges.add(Map.of("startMs", 0, "endMs", video.durationMs,
                        "reason", "AGENT_CANDIDATE_CHECKPOINT_MISSING"));
            }
            String recommendation = aggregate(assessments, ranges,
                    (String) analysisTask.get("contextStatus"));
            String reason = reportReason(recommendation, assessments, ranges);
            List<String> questions = assessments.stream()
                    .flatMap(row -> strings(row.unresolvedQuestions).stream())
                    .distinct().limit(20).toList();
            review.recommendation = recommendation;
            review.assessmentCount = assessments.size();
            review.reason = reason;
            review.unresolvedQuestions = encode(questions);
            review.unprocessedRanges = encode(ranges);
            transactions.executeWithoutResult(status -> {
                active(task.id, token);
                VideoRow current = videos.selectById(task.videoId);
                if (current == null || !task.videoVersion.equals(current.version)
                        || !"PENDING_REVIEW".equals(current.status)) {
                    throw new com.videocheak.review.ReviewTaskService.StaleVideoException();
                }
                if (mapper.finish(review) != 1) {
                    throw new StaleAgentException();
                }
            });
        } catch (Exception error) {
            String code = error instanceof AgentFailureException known
                    ? known.code : "RESULT_STORE_FAILED";
            transactions.executeWithoutResult(status -> mapper.fail(review.id,
                    task.generation, task.attempts, code));
            throw error;
        }
    }

    private AgentReviewRow prepare(ReviewTaskRow task, long analysisId,
            Map<String, Object> analysisTask, Map<String, Object> coverage) {
        active(task.id, task.executionToken);
        AgentReviewRow row = mapper.byTask(task.id);
        boolean resume = row != null
                && Objects.equals(row.videoVersion, task.videoVersion)
                && Objects.equals(row.analysisTaskId, analysisId)
                && Objects.equals(row.analysisVersion,
                        analysisTask.get("analysisVersion"))
                && Objects.equals(row.ruleVersion, task.ruleVersion)
                && Objects.equals(row.agentVersion, agentVersion)
                && Objects.equals(row.modelVersion, model.modelVersion())
                && Objects.equals(row.candidateLimit, maxCandidates)
                && Objects.equals(row.batchSize, batchSize);
        if (row == null) row = new AgentReviewRow();
        row.taskId = task.id;
        row.videoId = task.videoId;
        row.videoVersion = task.videoVersion;
        row.analysisTaskId = analysisId;
        row.analysisVersion = (String) analysisTask.get("analysisVersion");
        row.ruleVersion = task.ruleVersion;
        row.agentVersion = agentVersion;
        row.modelVersion = model.modelVersion();
        row.generation = task.generation;
        row.executionAttempt = task.attempts;
        row.coverageStatus = (String) coverage.get("status");
        row.candidateLimit = maxCandidates;
        row.batchSize = batchSize;
        if (row.id == null) mapper.create(row);
        else {
            if (mapper.restart(row) != 1) {
                throw new StaleAgentException();
            }
            if (!resume) {
                mapper.clearAssessments(row.id);
                mapper.clearTrace(row.id);
            }
            if (mapper.updateProgress(row.id, task.generation,
                    task.attempts, mapper.assessmentCount(row.id, null)) != 1) {
                throw new StaleAgentException();
            }
        }
        return row;
    }

    private AgentAssessmentRow assess(long reviewId, long analysisId,
            Map<String, Object> candidate, int step, String token)
            throws Exception {
        long candidateId = Long.parseLong((String) candidate.get("candidateId"));
        long start = ((Number) candidate.get("contextStartMs")).longValue();
        long end = ((Number) candidate.get("contextEndMs")).longValue();
        if (end - start > 60_000) end = start + 60_000;
        ContextInput context = nearbyContext(analysis, analysisId, start, end);
        trace(reviewId, step * 10 + 1, "TOOL", "getNearbyTranscript",
                0, 0, 0, "SUCCEEDED", null);
        List<Map<String, Object>> snippets = context.items();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> evidence =
                (List<Map<String, Object>>) candidate.get("evidence");
        List<byte[]> images = new ArrayList<>();
        for (Map<String, Object> item : evidence) {
            if (images.size() == 2) break;
            if (!Boolean.TRUE.equals(item.get("artifactAvailable"))) continue;
            try {
                images.add(analysis.evidenceImage(analysisId,
                        Long.parseLong((String) item.get("evidenceId"))));
            } catch (Exception missing) {
                // The text remains available; image loss becomes a review limitation.
            }
        }
        ModelInput input = boundedInput(candidate, snippets, images,
                evidence.size());
        snippets = input.context();
        images = input.images();
        long started = System.nanoTime();
        AgentModelClient.ModelResult response;
        try {
            response = model.assess(candidate, snippets, images, null);
            trace(reviewId, step * 10 + 2, "MODEL", null,
                    elapsed(started), response.inputTokens(),
                    response.outputTokens(), "SUCCEEDED", null);
        } catch (AgentFailureException error) {
            trace(reviewId, step * 10 + 2, "MODEL", null,
                    elapsed(started), 0, 0, "FAILED", error.code);
            if (requiresManualReview(error.code)) {
                return modelFailureAssessment(reviewId, candidate,
                        error.code);
            }
            throw error;
        }
        boolean rescanFailed = false;
        Object reviewSupplemental = null;
        List<byte[]> reviewImages = images;
        JsonNode request = response.decision().path("requestRescan");
        if (!request.isMissingNode() && !request.isNull()) {
            if (!request.isObject()) {
                throw new AgentFailureException("MODEL_OUTPUT_INVALID");
            }
            RescanMaterial supplemental = rescan(reviewId, candidate,
                    request, step * 10 + 3, token);
            rescanFailed = supplemental.failed();
            reviewSupplemental = supplemental.summary();
            reviewImages = supplemental.images();
            started = System.nanoTime();
            try {
                response = model.assess(candidate, snippets,
                        reviewImages, reviewSupplemental);
                trace(reviewId, step * 10 + 4, "MODEL", null,
                        elapsed(started), response.inputTokens(),
                        response.outputTokens(), "SUCCEEDED", null);
            } catch (AgentFailureException error) {
                trace(reviewId, step * 10 + 4, "MODEL", null,
                        elapsed(started), 0, 0, "FAILED", error.code);
                if (requiresManualReview(error.code)) {
                    return modelFailureAssessment(reviewId, candidate,
                            error.code);
                }
                throw error;
            }
            if (response.decision().hasNonNull("requestRescan")) {
                throw new AgentFailureException("MODEL_OUTPUT_INVALID");
            }
        }
        AgentAssessmentRow row;
        try {
            row = validate(reviewId, candidate, response.decision());
        } catch (AgentFailureException invalid) {
            if (!"MODEL_OUTPUT_INVALID".equals(invalid.code)) throw invalid;
            Map<String, Object> correction = correctionFor(
                    candidate, response.decision());
            started = System.nanoTime();
            try {
                response = model.assess(candidate, snippets, reviewImages,
                        reviewSupplemental, correction);
                trace(reviewId, step * 10 + 5, "MODEL", null,
                        elapsed(started), response.inputTokens(),
                        response.outputTokens(), "SUCCEEDED", null);
            } catch (AgentFailureException error) {
                trace(reviewId, step * 10 + 5, "MODEL", null,
                        elapsed(started), 0, 0, "FAILED", error.code);
                if (requiresManualReview(error.code)) {
                    return modelFailureAssessment(reviewId, candidate,
                            error.code);
                }
                throw error;
            }
            if (response.decision().hasNonNull("requestRescan")) {
                throw new AgentFailureException("MODEL_OUTPUT_INVALID");
            }
            row = validate(reviewId, candidate, response.decision());
        }
        List<String> limitations = new ArrayList<>();
        if (input.contextLimited()) {
            limitations.add("MODEL_CONTEXT_BUDGET_LIMITED");
        }
        if (input.imageLimited()) {
            limitations.add("MODEL_IMAGE_BUDGET_LIMITED");
        }
        if (context.truncated()) {
            limitations.add("CONTEXT_TRUNCATED");
        }
        if ("NOT_AVAILABLE".equals(context.status())) {
            limitations.add("CONTEXT_NOT_AVAILABLE");
        }
        if (images.isEmpty() && evidence.stream().anyMatch(item ->
                Boolean.TRUE.equals(item.get("artifactAvailable")))) {
            limitations.add("EVIDENCE_IMAGE_UNAVAILABLE");
        }
        if (rescanFailed) limitations.add("RESCAN_INCOMPLETE");
        applyEvidenceLimitations(row, limitations, candidate);
        return row;
    }

    static void applyEvidenceLimitations(AgentAssessmentRow row,
            List<String> limitations, Map<String, Object> candidate) {
        row.coverageLimitations = encode(limitations);
        if (!"ALLOW".equals(row.recommendation)) return;
        if (blocksAllow(limitations, candidate)) {
            row.recommendation = "ANALYSIS_INCOMPLETE";
        } else if (limitations.contains("MODEL_IMAGE_BUDGET_LIMITED")
                && row.exceptionConsidered != null
                && !row.exceptionConsidered.isBlank()) {
            row.recommendation = "REVIEW_REQUIRED";
            row.reason += "；画面证据仅部分采样，允许例外需人工核对。";
            row.unresolvedQuestions = encode(List.of(
                    "画面证据仅部分采样，允许例外需人工核对"));
        }
    }

    static boolean blocksAllow(List<String> limitations,
            Map<String, Object> candidate) {
        if (limitations.stream().anyMatch(code ->
                !"MODEL_IMAGE_BUDGET_LIMITED".equals(code))) {
            return true;
        }
        return limitations.contains("MODEL_IMAGE_BUDGET_LIMITED")
                && ((List<?>) candidate.getOrDefault("types", List.of()))
                        .contains("CODE");
    }

    static ModelInput boundedInput(Map<String, Object> candidate,
            List<Map<String, Object>> context, List<byte[]> images,
            int evidenceCount) {
        long center = (((Number) candidate.get("startMs")).longValue()
                + ((Number) candidate.get("endMs")).longValue()) / 2;
        List<Map<String, Object>> grouped = groupOcrByFrame(context);
        List<Map<String, Object>> selected = grouped.stream()
                .sorted(java.util.Comparator
                        .comparingInt((Map<String, Object> item) ->
                                "ASR".equals(item.get("source")) ? 0 : 1)
                        .thenComparingLong(item -> Math.abs(
                                (((Number) item.get("startMs")).longValue()
                                        + ((Number) item.get("endMs")).longValue())
                                        / 2 - center)))
                .limit(40)
                .sorted(java.util.Comparator.comparingLong(item ->
                        ((Number) item.get("startMs")).longValue()))
                .toList();
        boolean imageLimited = evidenceCount > 10 && images.size() > 1;
        List<byte[]> selectedImages = imageLimited
                ? List.of(images.getFirst()) : List.copyOf(images);
        return new ModelInput(selected, selectedImages,
                selected.size() < grouped.size(), imageLimited);
    }

    private static List<Map<String, Object>> groupOcrByFrame(
            List<Map<String, Object>> context) {
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (int index = 0; index < context.size(); index++) {
            Map<String, Object> item = context.get(index);
            String key = "OCR".equals(item.get("source"))
                    ? "OCR:" + item.get("startMs")
                    : "ITEM:" + index;
            groups.computeIfAbsent(key, unused -> new ArrayList<>()).add(item);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (List<Map<String, Object>> frame : groups.values()) {
            if (frame.size() == 1) {
                result.add(frame.getFirst());
                continue;
            }
            Map<String, Object> first = frame.getFirst();
            Map<String, Object> combined = new LinkedHashMap<>();
            combined.put("source", "OCR");
            combined.put("startMs", first.get("startMs"));
            combined.put("endMs", frame.stream().mapToLong(item ->
                    ((Number) item.get("endMs")).longValue()).max()
                    .orElse(((Number) first.get("endMs")).longValue()));
            combined.put("contextIds", frame.stream().map(item ->
                    item.get("contextId")).filter(Objects::nonNull).toList());
            combined.put("rawText", String.join("\n", frame.stream()
                    .map(item -> Objects.toString(item.get("rawText"), ""))
                    .toList()));
            result.add(combined);
        }
        return result;
    }

    record ModelInput(List<Map<String, Object>> context,
            List<byte[]> images, boolean contextLimited,
            boolean imageLimited) { }

    static ContextInput nearbyContext(AnalysisService analysis,
            long analysisId, long startMs, long endMs) {
        Map<String, Map<String, Object>> items = new LinkedHashMap<>();
        boolean truncated = false;
        String status = "NOT_AVAILABLE";
        for (long at = startMs; at < endMs; at += 15_000) {
            Map<String, Object> page = analysis.context(analysisId, at,
                    Math.min(endMs, at + 15_000));
            status = Objects.toString(page.get("status"), "NOT_AVAILABLE");
            truncated |= Boolean.TRUE.equals(page.get("truncated"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows =
                    (List<Map<String, Object>>) page.get("items");
            for (Map<String, Object> row : rows) {
                items.putIfAbsent(Objects.toString(row.get("contextId")), row);
            }
        }
        return new ContextInput(new ArrayList<>(items.values()),
                truncated, status);
    }

    record ContextInput(List<Map<String, Object>> items,
            boolean truncated, String status) { }

    private static boolean requiresManualReview(String code) {
        return Set.of("MODEL_CONTENT_FILTERED", "MODEL_REQUEST_REJECTED",
                "MODEL_REQUEST_TOO_LARGE", "MODEL_OUTPUT_TRUNCATED",
                "MODEL_OUTPUT_INVALID").contains(code);
    }

    private AgentAssessmentRow modelFailureAssessment(long reviewId,
            Map<String, Object> candidate, String code) {
        var decision = json.createObjectNode();
        decision.put("recommendation", "REVIEW_REQUIRED");
        decision.put("reason", "模型未返回可用审核结论；请人工核对原始证据。");
        decision.putArray("ruleIds");
        decision.putArray("evidenceIds");
        decision.putArray("counterEvidenceIds");
        decision.putNull("exceptionConsidered");
        decision.putArray("unresolvedQuestions")
                .add("模型未返回可用审核结论");
        AgentAssessmentRow row = validate(reviewId, candidate, decision);
        row.coverageLimitations = encode(List.of(code));
        return row;
    }

    private static Map<String, Object> correctionFor(
            Map<String, Object> candidate, JsonNode previousDecision) {
        Map<String, Object> correction = new LinkedHashMap<>();
        correction.put("previousDecision", previousDecision);
        correction.put("validRuleIds", RULES.stream().sorted().toList());
        correction.put("validEvidenceIds", candidate.get("evidenceIds"));
        correction.put("instruction", "上次结果未通过格式和引用校验。请重新独立核对原始材料，"
                + "只使用 validRuleIds 和 validEvidenceIds；"
                + "nearbyContext 的编号不得作为证据 ID。"
                + "无法确认允许例外时选 REVIEW_REQUIRED，且不要编造证据。"
                + "只返回符合字段要求的 JSON 对象，不再请求补查。");
        return correction;
    }

    private RescanMaterial rescan(long reviewId,
            Map<String, Object> candidate, JsonNode request, int step,
            String token)
            throws Exception {
        long candidateId = Long.parseLong((String) candidate.get("candidateId"));
        long start = request.path("startMs").asLong(-1);
        long end = request.path("endMs").asLong(-1);
        String reason = request.path("reason").asText("").trim();
        if (start < ((Number) candidate.get("contextStartMs")).longValue()
                || end > ((Number) candidate.get("contextEndMs")).longValue()
                || end <= start || end - start > 30_000
                || reason.isBlank() || reason.length() > 300) {
            throw new AgentFailureException("TOOL_DENIED");
        }
        long started = System.nanoTime();
        AdEvidenceProcessor.WindowInspection inspection;
        try {
            AgentReviewRow review = mapper.byId(reviewId);
            inspection = analysis.inspectWindow(review.analysisTaskId,
                    candidateId, start, end);
        } catch (Exception error) {
            trace(reviewId, step, "TOOL", "requestRescan", elapsed(started),
                    0, 0, "FAILED", "RESCAN_UNAVAILABLE");
            throw error;
        }
        List<Map<String, Object>> texts = inspection.result().contexts()
                .stream().limit(100).map(item -> Map.<String, Object>of(
                        "source", item.source(), "startMs", item.startMs(),
                        "endMs", item.endMs(), "text", item.rawText()))
                .toList();
        List<Map<String, Object>> hits = inspection.result().hits().stream()
                .limit(100).map(item -> Map.<String, Object>of(
                        "source", item.source(), "startMs", item.startMs(),
                        "endMs", item.endMs(), "text", item.rawText(),
                        "types", item.types())).toList();
        List<String> keys = new ArrayList<>();
        List<byte[]> images = new ArrayList<>();
        AgentReviewRow review = mapper.byId(reviewId);
        active(review.taskId, token);
        try {
            int index = 0;
            for (AdEvidenceProcessor.FrameSnapshot frame :
                    inspection.snapshots()) {
                if (images.size() == 2) break;
                String key = "agent-rescan/" + reviewId + "/g"
                        + review.generation + "/a" + review.executionAttempt
                        + "/c" + candidateId + "/" + index++ + ".jpg";
                storage.putEvidence(key, frame.jpeg(), "image/jpeg");
                keys.add(key);
                images.add(frame.jpeg());
            }
            AgentRescanRow row = new AgentRescanRow();
            row.agentReviewId = reviewId;
            row.candidateId = candidateId;
            row.generation = review.generation;
            row.executionAttempt = review.executionAttempt;
            row.startMs = start;
            row.endMs = end;
            row.reason = reason;
            row.coverageJson = encode(inspection.result().coverage());
            row.contextJson = encode(texts);
            row.hitsJson = encode(hits);
            row.snapshotKeysJson = encode(keys);
            mapper.addRescan(row);
        } catch (Exception error) {
            for (String key : keys) {
                try { storage.delete(key); } catch (Exception ignored) { }
            }
            throw error;
        }
        trace(reviewId, step, "TOOL", "requestRescan", elapsed(started),
                0, 0, "SUCCEEDED", null);
        Map<String, Object> summary = Map.of(
                "startMs", start, "endMs", end,
                "coverage", inspection.result().coverage(),
                "contexts", texts, "hits", hits,
                "snapshotCount", images.size());
        boolean failed = inspection.result().coverage().stream().anyMatch(
                item -> item.failureCode() != null);
        return new RescanMaterial(summary, images, failed);
    }

    private record RescanMaterial(Map<String, Object> summary,
                                  List<byte[]> images, boolean failed) { }

    static AgentAssessmentRow validate(long reviewId,
            Map<String, Object> candidate, JsonNode decision) {
        String recommendation = decision.path("recommendation").asText();
        String reason = decision.path("reason").asText();
        if (!RESULTS.contains(recommendation) || reason.isBlank()
                || reason.length() > 1000) {
            throw new AgentFailureException("MODEL_OUTPUT_INVALID");
        }
        List<String> ruleIds = array(decision.path("ruleIds"), 10);
        List<String> evidenceIds = array(decision.path("evidenceIds"), 20);
        List<String> counterIds = array(decision.path("counterEvidenceIds"), 20);
        List<String> questions = array(decision.path("unresolvedQuestions"), 10);
        if (!RULES.containsAll(ruleIds)) {
            throw new AgentFailureException("MODEL_OUTPUT_INVALID");
        }
        @SuppressWarnings("unchecked")
        Set<String> allowed = new LinkedHashSet<>(
                (List<String>) candidate.get("evidenceIds"));
        if (!allowed.containsAll(evidenceIds)
                || !allowed.containsAll(counterIds)
                || ("VIOLATION".equals(recommendation)
                    && (evidenceIds.isEmpty() || ruleIds.stream()
                    .noneMatch(id -> id.startsWith("AD_"))))) {
            throw new AgentFailureException("MODEL_OUTPUT_INVALID");
        }
        AgentAssessmentRow row = new AgentAssessmentRow();
        row.agentReviewId = reviewId;
        row.candidateId = Long.parseLong((String) candidate.get("candidateId"));
        row.startMs = ((Number) candidate.get("startMs")).longValue();
        row.endMs = ((Number) candidate.get("endMs")).longValue();
        row.contextStartMs = ((Number) candidate.get("contextStartMs")).longValue();
        row.contextEndMs = ((Number) candidate.get("contextEndMs")).longValue();
        row.recommendation = recommendation;
        row.ruleIds = encode(ruleIds);
        row.evidenceIds = encode(evidenceIds);
        row.counterEvidenceIds = encode(counterIds);
        row.unresolvedQuestions = encode(questions);
        row.reason = reason;
        row.exceptionConsidered = decision.path("exceptionConsidered")
                .isNull() ? null : decision.path("exceptionConsidered").asText(null);
        if (row.exceptionConsidered != null
                && row.exceptionConsidered.length() > 500) {
            throw new AgentFailureException("MODEL_OUTPUT_INVALID");
        }
        if ("ALLOW".equals(row.recommendation)) {
            DirectInviteEvidence directInvite =
                    directOutboundInviteEvidence(candidate);
            if (directInvite != null) {
                row.recommendation = "VIOLATION";
                row.ruleIds = encode(List.of("AD_EXTERNAL_CHANNEL"));
                row.evidenceIds = encode(List.of(directInvite.evidenceId()));
                row.reason = ("OCR".equals(directInvite.source())
                        ? "画面文字" : "语音")
                        + "明确引导观众到站外网站或 APP 执行动作；"
                        + "官方渠道身份和附近的客服电话不构成此项例外。";
                row.unresolvedQuestions = "[]";
            }
        }
        boolean reliesOnException = ruleIds.stream().anyMatch(id ->
                id.startsWith("AD_") || id.startsWith("EX_"));
        if ("ALLOW".equals(row.recommendation)
                && (evidenceIds.isEmpty() || !questions.isEmpty()
                || (reliesOnException && (row.exceptionConsidered == null
                || row.exceptionConsidered.isBlank())))) {
            row.recommendation = "REVIEW_REQUIRED";
            List<String> unresolved = new ArrayList<>(questions);
            if (evidenceIds.isEmpty()) {
                unresolved.add("允许结论缺少候选证据引用");
            }
            if (reliesOnException && (row.exceptionConsidered == null
                    || row.exceptionConsidered.isBlank())) {
                unresolved.add("允许例外缺少明确说明");
            }
            row.unresolvedQuestions = encode(unresolved);
        }
        if ("ALLOW".equals(row.recommendation)
                && ((List<?>) candidate.getOrDefault("types", List.of()))
                        .contains("EXTERNAL_CHANNEL")
                && ruleIds.contains("EX_PUBLIC_SERVICE")) {
            row.recommendation = "REVIEW_REQUIRED";
            List<String> unresolved = new ArrayList<>(questions);
            unresolved.add("公共服务电话例外不能豁免网站或 APP 引导");
            row.unresolvedQuestions = encode(unresolved);
        }
        return row;
    }

    private static DirectInviteEvidence directOutboundInviteEvidence(
            Map<String, Object> candidate) {
        if (!((List<?>) candidate.getOrDefault("types", List.of()))
                .contains("EXTERNAL_CHANNEL")) {
            return null;
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> evidence =
                (List<Map<String, Object>>) candidate.getOrDefault(
                        "evidence", List.of());
        for (Map<String, Object> item : evidence) {
            String source = Objects.toString(item.get("source"), "");
            if (!"ASR".equals(source) && !"OCR".equals(source)) continue;
            if ("OCR".equals(source)
                    && (!(item.get("recognitionConfidence") instanceof Number score)
                    || score.doubleValue() < 0.85)) {
                continue;
            }
            String normalized = java.text.Normalizer.normalize(
                    Objects.toString(item.get("rawText"), ""),
                    java.text.Normalizer.Form.NFKC)
                    .toLowerCase(java.util.Locale.ROOT)
                    .replaceAll("[\\t ]+", "");
            for (String clause : normalized.split("[。！？!?；;，,\\r\\n]+")) {
                boolean directedAtViewer = "ASR".equals(source)
                        ? OUTBOUND_AUDIENCE.matcher(clause).find()
                        : OCR_DIRECT_INVITE.matcher(clause).find();
                if (!directedAtViewer
                        || OUTBOUND_NEGATION.matcher(clause).find()) {
                    continue;
                }
                Matcher actions = OUTBOUND_ACTION.matcher(clause);
                while (actions.find()) {
                    Matcher destinations = OUTBOUND_DESTINATION.matcher(clause);
                    while (destinations.find()) {
                        int gap = Math.max(0, Math.max(
                                destinations.start() - actions.end(),
                                actions.start() - destinations.end()));
                        if (gap <= 80) {
                            String id = Objects.toString(
                                    item.get("evidenceId"), "");
                            if (!id.isBlank()) {
                                return new DirectInviteEvidence(id, source);
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    private record DirectInviteEvidence(String evidenceId, String source) { }

    private static List<String> array(JsonNode node, int max) {
        if (!node.isArray() || node.size() > max) {
            throw new AgentFailureException("MODEL_OUTPUT_INVALID");
        }
        List<String> items = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual() || item.asText().isBlank()
                    || item.asText().length() > 300) {
                throw new AgentFailureException("MODEL_OUTPUT_INVALID");
            }
            items.add(item.asText());
        }
        return items;
    }

    static String aggregate(List<AgentAssessmentRow> assessments,
            List<Map<String, Object>> ranges, String contextStatus) {
        if (assessments.stream().anyMatch(row ->
                "VIOLATION".equals(row.recommendation))) return "VIOLATION";
        if (!ranges.isEmpty() || !"COMPLETE".equals(contextStatus)
                || assessments.stream().anyMatch(row ->
                "ANALYSIS_INCOMPLETE".equals(row.recommendation))) {
            return "ANALYSIS_INCOMPLETE";
        }
        if (assessments.stream().anyMatch(row ->
                "REVIEW_REQUIRED".equals(row.recommendation))) {
            return "REVIEW_REQUIRED";
        }
        return "ALLOW";
    }

    private static String reportReason(String recommendation,
            List<AgentAssessmentRow> assessments,
            List<Map<String, Object>> ranges) {
        return switch (recommendation) {
            case "VIOLATION" -> assessments.stream()
                    .filter(item -> "VIOLATION".equals(item.recommendation))
                    .limit(3).map(item -> "候选 " + item.candidateId + "："
                            + item.reason).reduce((a, b) -> a + "；" + b)
                    .orElse("存在有证据引用的广告引流候选，请人工核对。");
            case "ANALYSIS_INCOMPLETE" -> "分析材料有缺口或超出处理预算，请补查。"
                    + (ranges.isEmpty() ? "" : "缺口数：" + ranges.size());
            case "REVIEW_REQUIRED" -> assessments.stream()
                    .filter(item -> "REVIEW_REQUIRED".equals(item.recommendation))
                    .limit(3).map(item -> "候选 " + item.candidateId + "："
                            + item.reason).reduce((a, b) -> a + "；" + b)
                    .orElse("候选的引流意图或允许例外仍需人工判断。");
            default -> assessments.isEmpty()
                    ? "预定分析完成，未发现广告引流候选。"
                    : "候选均有允许理由，未发现可确认的广告引流。";
        };
    }

    private ReviewTaskRow active(long taskId, String token) {
        ReviewTaskRow task = tasks.byId(taskId);
        if (task == null || !"RUNNING".equals(task.status)
                || !"AGENT_REVIEW".equals(task.currentStage)
                || !token.equals(task.executionToken)) {
            throw new StaleAgentException();
        }
        return task;
    }

    private void trace(long id, int step, String kind, String tool,
            long duration, int inputTokens, int outputTokens,
            String status, String error) {
        AgentTraceRow row = new AgentTraceRow();
        row.agentReviewId = id;
        row.step = step;
        row.kind = kind;
        row.toolName = tool;
        row.durationMs = duration;
        row.inputTokens = inputTokens;
        row.outputTokens = outputTokens;
        row.status = status;
        row.errorCode = error;
        mapper.addTrace(row);
    }

    private static long elapsed(long started) {
        return Duration.ofNanos(System.nanoTime() - started).toMillis();
    }

    private static String encode(Object value) {
        try {
            return new ObjectMapper().writeValueAsString(value);
        } catch (JsonProcessingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private List<String> strings(String value) {
        if (value == null) return List.of();
        try {
            return json.readValue(value, new TypeReference<List<String>>() { });
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    private Object decoded(String value) {
        if (value == null) return List.of();
        try {
            return json.readValue(value, Object.class);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    public String reviewId(long taskId) {
        AgentReviewRow row = mapper.byTask(taskId);
        return row == null ? null : String.valueOf(row.id);
    }

    private AgentReviewRow require(long id) {
        AgentReviewRow row = mapper.byId(id);
        if (row == null || id < 1) throw missing("AGENT_REVIEW_NOT_FOUND");
        VideoRow video = videos.selectById(row.videoId);
        if (video == null || "DELETED".equals(video.status)) {
            throw missing("AGENT_REVIEW_NOT_FOUND");
        }
        return row;
    }

    public Map<String, Object> summary(long id) {
        AgentReviewRow row = require(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("agentReviewId", String.valueOf(row.id));
        result.put("taskId", String.valueOf(row.taskId));
        result.put("videoId", String.valueOf(row.videoId));
        result.put("videoVersion", row.videoVersion);
        result.put("analysisTaskId", String.valueOf(row.analysisTaskId));
        result.put("analysisVersion", row.analysisVersion);
        result.put("ruleVersion", row.ruleVersion);
        result.put("agentVersion", row.agentVersion);
        result.put("modelVersion", row.modelVersion);
        result.put("status", row.status);
        result.put("recommendation", row.recommendation);
        result.put("assessmentCount", row.assessmentCount);
        result.put("candidateCount", analysis.task(row.analysisTaskId).get("candidateCount"));
        result.put("candidateLimit", row.candidateLimit);
        result.put("batchSize", row.batchSize);
        result.put("coverageStatus", row.coverageStatus);
        result.put("failureCode", row.failureCode);
        result.put("startedAt", row.startedAt);
        result.put("completedAt", row.completedAt);
        return result;
    }

    public Map<String, Object> assessments(long id, int page, int size,
            String recommendation) {
        require(id);
        if (page < 1 || page > 10000 || size < 1 || size > 100
                || (recommendation != null && !RESULTS.contains(recommendation))) {
            throw Api.bad("VALIDATION_FAILED", "查询参数无效");
        }
        return Map.of("items", mapper.assessments(id, recommendation,
                (page - 1) * size, size).stream()
                .map(this::assessmentSummary).toList(),
                "page", page, "pageSize", size,
                "total", mapper.assessmentCount(id, recommendation));
    }

    private Map<String, Object> assessmentSummary(AgentAssessmentRow row) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("candidateId", String.valueOf(row.candidateId));
        result.put("startMs", row.startMs);
        result.put("endMs", row.endMs);
        result.put("recommendation", row.recommendation);
        result.put("ruleIds", decoded(row.ruleIds));
        result.put("evidenceIds", decoded(row.evidenceIds));
        return result;
    }

    public Map<String, Object> assessment(long id, long candidateId) {
        AgentReviewRow review = require(id);
        AgentAssessmentRow row = mapper.assessment(id, candidateId);
        if (row == null) throw missing("ASSESSMENT_NOT_FOUND");
        Map<String, Object> result = assessmentSummary(row);
        result.put("reason", row.reason);
        result.put("exceptionConsidered", row.exceptionConsidered);
        result.put("counterEvidenceIds", decoded(row.counterEvidenceIds));
        result.put("unresolvedQuestions", decoded(row.unresolvedQuestions));
        result.put("contextStartMs", row.contextStartMs);
        result.put("contextEndMs", row.contextEndMs);
        result.put("coverageLimitations", decoded(row.coverageLimitations));
        result.put("rescanIds", mapper.rescans(id, candidateId,
                review.generation, review.executionAttempt).stream()
                .map(item -> String.valueOf(item.id)).toList());
        return result;
    }

    public Map<String, Object> rescanDetail(long id, long rescanId) {
        AgentReviewRow review = require(id);
        AgentRescanRow row = mapper.rescan(id, rescanId,
                review.generation, review.executionAttempt);
        if (row == null) throw missing("RESCAN_NOT_FOUND");
        @SuppressWarnings("unchecked")
        List<String> keys = (List<String>) decoded(row.snapshotKeysJson);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rescanId", String.valueOf(row.id));
        result.put("candidateId", String.valueOf(row.candidateId));
        result.put("startMs", row.startMs);
        result.put("endMs", row.endMs);
        result.put("reason", row.reason);
        result.put("coverage", decoded(row.coverageJson));
        result.put("contexts", decoded(row.contextJson));
        result.put("hits", decoded(row.hitsJson));
        result.put("snapshotUrls", keys.stream().map(storage::readUrl).toList());
        return result;
    }

    public Map<String, Object> report(long id) {
        AgentReviewRow row = require(id);
        if (!"COMPLETED".equals(row.status)) {
            throw Api.conflict("REPORT_NOT_READY", "建议尚未生成");
        }
        List<AgentAssessmentRow> items = mapper.allAssessments(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("agentReviewId", String.valueOf(row.id));
        result.put("taskId", String.valueOf(row.taskId));
        result.put("videoId", String.valueOf(row.videoId));
        result.put("videoVersion", row.videoVersion);
        result.put("scope", "AD_DIVERSION");
        result.put("recommendation", row.recommendation);
        result.put("ruleVersion", row.ruleVersion);
        result.put("agentVersion", row.agentVersion);
        result.put("modelVersion", row.modelVersion);
        result.put("assessmentCount", row.assessmentCount);
        result.put("candidateCount", analysis.task(row.analysisTaskId).get("candidateCount"));
        result.put("candidateLimit", row.candidateLimit);
        result.put("batchSize", row.batchSize);
        result.put("candidateIds", items.stream()
                .map(item -> String.valueOf(item.candidateId)).toList());
        result.put("evidenceIds", items.stream()
                .flatMap(item -> strings(item.evidenceIds).stream())
                .distinct().toList());
        result.put("reason", row.reason);
        result.put("unresolvedQuestions", decoded(row.unresolvedQuestions));
        result.put("unprocessedRanges", decoded(row.unprocessedRanges));
        result.put("coverageStatus", row.coverageStatus);
        result.put("generatedAt", row.completedAt);
        return result;
    }

    public Map<String, Object> trace(long id, int page, int size) {
        require(id);
        if (page < 1 || page > 10000 || size < 1 || size > 100) {
            throw Api.bad("VALIDATION_FAILED", "查询参数无效");
        }
        List<Map<String, Object>> items = mapper.trace(id,
                (page - 1) * size, size).stream().map(row -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("step", row.step);
            item.put("kind", row.kind);
            item.put("toolName", row.toolName);
            item.put("durationMs", row.durationMs);
            item.put("inputTokens", row.inputTokens);
            item.put("outputTokens", row.outputTokens);
            item.put("status", row.status);
            item.put("errorCode", row.errorCode);
            item.put("createdAt", row.createdAt);
            return item;
        }).toList();
        return Map.of("items", items, "page", page,
                "pageSize", size, "total", mapper.traceCount(id));
    }

    private static Api.Problem missing(String code) {
        return new Api.Problem(HttpStatus.NOT_FOUND, code, "资源不存在");
    }

    public static class StaleAgentException extends RuntimeException { }

    public static class AgentFailureException extends RuntimeException {
        public final String code;
        public AgentFailureException(String code) {
            super(code);
            this.code = code;
        }
    }
}
