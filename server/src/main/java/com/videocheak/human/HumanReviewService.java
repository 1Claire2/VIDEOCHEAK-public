package com.videocheak.human;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.agent.AgentReviewService;
import com.videocheak.analysis.AnalysisService;
import com.videocheak.common.Api;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import com.videocheak.review.ReviewEventMapper;
import com.videocheak.review.ReviewStageMapper;
import com.videocheak.review.ReviewTaskMapper;
import com.videocheak.review.ReviewTaskRow;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HumanReviewService {
    private static final Set<String> CATEGORIES = Set.of(
            "SEXUAL_CONTENT", "VIOLENCE_POLITICS",
            "AD_DIVERSION", "BAD_VISUAL");
    private static final Set<String> REASON_CODES = Set.of(
            "SEXUAL_CONTENT", "VIOLENCE_POLITICS",
            "AD_DIVERSION", "BAD_VISUAL", "OTHER");
    private static final Duration LEASE = Duration.ofMinutes(20);
    private static final Duration MAX_CLAIM = Duration.ofHours(3);

    private final HumanReviewMapper mapper;
    private final ReviewTaskMapper tasks;
    private final ReviewStageMapper stages;
    private final ReviewEventMapper events;
    private final VideoMapper videos;
    private final MediaStorage storage;
    private final AnalysisService analysis;
    private final AgentReviewService agent;
    private final ObjectMapper json;

    public HumanReviewService(HumanReviewMapper mapper, ReviewTaskMapper tasks,
            ReviewStageMapper stages, ReviewEventMapper events,
            VideoMapper videos, MediaStorage storage,
            AnalysisService analysis, AgentReviewService agent,
            ObjectMapper json) {
        this.mapper = mapper;
        this.tasks = tasks;
        this.stages = stages;
        this.events = events;
        this.videos = videos;
        this.storage = storage;
        this.analysis = analysis;
        this.agent = agent;
        this.json = json;
    }

    public record ClaimInput(String clientRequestId) { }
    public record RenewInput(Integer version) { }
    public record EvidenceInput(Long startMs, Long endMs, String category,
                                String note, String analysisEvidenceId) { }
    public record Submission(String clientRequestId, Integer assignmentVersion,
            Integer videoVersion, String decision, List<String> checkedCategories,
            String reasonCode, String reason, List<EvidenceInput> evidence) { }
    public record ClaimResult(boolean created, Map<String, Object> data) { }
    public record FaultInput(String reason, String description) { }
    public record ResolveFaultInput(String resolution) { }

    @Transactional
    public void ensureCase(ReviewTaskRow task) {
        if (task == null || !Set.of("SUCCEEDED", "FAILED").contains(task.status)
                || stages.mediaSucceeded(task.id) == 0
                || mapper.byTask(task.id) != null) {
            return;
        }
        VideoRow video = videos.selectById(task.videoId);
        if (video == null || !"PENDING_REVIEW".equals(video.status)
                || !task.videoVersion.equals(video.version)) {
            return;
        }
        HumanCaseRow row = new HumanCaseRow();
        row.taskId = task.id;
        row.videoId = task.videoId;
        row.videoVersion = task.videoVersion;
        row.reviewRound = task.reviewRound;
        row.ruleVersion = task.ruleVersion;
        if (mapper.addCase(row) != 1) return;
        for (int slot = 1; slot <= 3; slot++) {
            mapper.addSlot(row.id, slot);
        }
        mapper.addAction(row.id, null, null, "CASE_CREATED");
    }

    @Transactional
    public ClaimResult claim(long caseId, long reviewer,
                             ClaimInput input) {
        String requestId = requireRequestId(input == null
                ? null : input.clientRequestId());
        String operation = "CLAIM:" + caseId;
        Map<String, Object> cached = beginRequest(reviewer, requestId,
                operation, Map.of("caseId", caseId));
        if (cached != null) return new ClaimResult(false, cached);

        HumanCaseRow reviewCase = requireLockedCase(caseId);
        VideoRow video = activeVideo(reviewCase);
        boolean initial = Set.of("INITIAL_PENDING", "INITIAL_IN_PROGRESS")
                .contains(reviewCase.status);
        boolean arbitration = Set.of("ARBITRATION_PENDING",
                "ARBITRATION_IN_PROGRESS").contains(reviewCase.status);
        if (!initial && !arbitration) {
            throw Api.conflict("CASE_STATE_CONFLICT", "案件当前不可领取");
        }
        if (mapper.voteByReviewer(caseId, reviewer) != null
                || mapper.activeAssignment(caseId, reviewer) != null) {
            throw Api.conflict("ASSIGNMENT_STATE_CONFLICT", "已参与此案件");
        }
        HumanAssignmentRow selected = null;
        Instant now = Instant.now();
        for (HumanAssignmentRow slot : mapper.slots(caseId)) {
            if ((initial && slot.slot > 3)
                    || (arbitration && slot.slot != 4)) continue;
            if ("AVAILABLE".equals(slot.status)
                    || ("CLAIMED".equals(slot.status)
                        && slot.leaseUntil.isBefore(now))) {
                selected = slot;
                break;
            }
        }
        if (selected == null) {
            throw Api.conflict("NO_SLOT_AVAILABLE", "暂无可领取席位");
        }
        Long previous = selected.reviewerId;
        if (mapper.claimSlot(selected.id, reviewer,
                now.plus(LEASE)) != 1) {
            throw Api.conflict("NO_SLOT_AVAILABLE", "席位已被领取");
        }
        if ("INITIAL_PENDING".equals(reviewCase.status)) {
            mapper.changeStatus(caseId, "INITIAL_PENDING",
                    "INITIAL_IN_PROGRESS");
        } else if ("ARBITRATION_PENDING".equals(reviewCase.status)) {
            mapper.changeStatus(caseId, "ARBITRATION_PENDING",
                    "ARBITRATION_IN_PROGRESS");
        }
        mapper.addAction(caseId, selected.id, reviewer,
                previous == null ? "CLAIMED" : "REASSIGNED");
        Map<String, Object> result = assignmentMap(mapper.assignment(selected.id));
        finishRequest(reviewer, requestId, result);
        return new ClaimResult(true, result);
    }

    @Transactional
    public Map<String, Object> renew(long assignmentId, long reviewer,
                                      RenewInput input) {
        if (input == null || input.version() == null
                || input.version() < 0) {
            throw Api.bad("VALIDATION_FAILED", "席位版本无效");
        }
        HumanAssignmentRow found = mapper.assignment(assignmentId);
        if (found == null) throw missing("ASSIGNMENT_NOT_FOUND");
        HumanCaseRow reviewCase = requireLockedCase(found.caseId);
        HumanAssignmentRow slot = requireLockedAssignment(assignmentId);
        activeVideo(reviewCase);
        if (!reviewerEquals(slot, reviewer)
                || !"CLAIMED".equals(slot.status)) {
            throw missing("ASSIGNMENT_NOT_FOUND");
        }
        Instant now = Instant.now();
        if (slot.leaseUntil.isBefore(now)) {
            throw Api.conflict("LEASE_EXPIRED", "领取已过期");
        }
        if (!slot.version.equals(input.version())) {
            throw Api.conflict("VERSION_CONFLICT", "席位版本已变化");
        }
        Instant maximum = slot.claimedAt.plus(MAX_CLAIM);
        if (!maximum.isAfter(now)) {
            throw Api.conflict("LEASE_EXPIRED", "最长审核时间已用完");
        }
        Instant lease = now.plus(LEASE);
        if (lease.isAfter(maximum)) lease = maximum;
        if (mapper.renew(slot.id, reviewer, slot.version, lease) != 1) {
            throw Api.conflict("VERSION_CONFLICT", "席位版本已变化");
        }
        mapper.addAction(slot.caseId, slot.id, reviewer, "RENEWED");
        return assignmentMap(mapper.assignment(slot.id));
    }

    @Transactional
    public Map<String, Object> reportFault(long assignmentId, long reviewer,
                                            FaultInput input) {
        if (input == null || input.reason() == null
                || !Set.of("UNPLAYABLE", "MISSING_MATERIAL",
                "TECHNICAL_ERROR").contains(input.reason())
                || input.description() == null
                || input.description().isBlank()
                || input.description().length() > 500) {
            throw Api.bad("VALIDATION_FAILED", "报障参数无效");
        }
        HumanAssignmentRow found = mapper.assignment(assignmentId);
        if (found == null) throw missing("ASSIGNMENT_NOT_FOUND");
        HumanCaseRow reviewCase = requireLockedCase(found.caseId);
        HumanAssignmentRow slot = requireLockedAssignment(assignmentId);
        if (!reviewerEquals(slot, reviewer)
                || !"CLAIMED".equals(slot.status)) {
            throw missing("ASSIGNMENT_NOT_FOUND");
        }
        if (slot.leaseUntil.isBefore(Instant.now())) {
            throw Api.conflict("LEASE_EXPIRED", "领取已过期");
        }
        if (!Set.of("INITIAL_IN_PROGRESS",
                "ARBITRATION_IN_PROGRESS").contains(reviewCase.status)) {
            throw Api.conflict("CASE_STATE_CONFLICT", "案件当前不可报障");
        }
        if (mapper.pauseCase(reviewCase.id, reviewCase.status) != 1) {
            throw Api.conflict("CASE_STATE_CONFLICT", "案件状态已变化");
        }
        HumanFaultRow fault = new HumanFaultRow();
        fault.caseId = reviewCase.id;
        fault.assignmentId = assignmentId;
        fault.reporterId = reviewer;
        fault.reason = input.reason();
        fault.description = input.description().trim();
        mapper.addFault(fault);
        mapper.addAction(reviewCase.id, assignmentId,
                reviewer, "FAULT_REPORTED");
        return Map.of("faultId", String.valueOf(fault.id),
                "caseStatus", "PAUSED");
    }

    public Map<String, Object> openFaults(int page, int size) {
        checkPage(page, size);
        List<Map<String, Object>> items = mapper.openFaults(
                (page - 1) * size, size).stream().map(row ->
                Map.<String, Object>of(
                        "faultId", String.valueOf(row.id),
                        "caseId", String.valueOf(row.caseId),
                        "assignmentId", String.valueOf(row.assignmentId),
                        "reason", row.reason,
                        "description", row.description,
                        "createdAt", row.createdAt)).toList();
        return pageResult(items, page, size, mapper.openFaultCount());
    }

    @Transactional
    public Map<String, Object> resolveFault(long faultId, long admin,
                                             ResolveFaultInput input) {
        if (input == null || input.resolution() == null
                || input.resolution().isBlank()
                || input.resolution().length() > 500) {
            throw Api.bad("VALIDATION_FAILED", "处理说明无效");
        }
        HumanFaultRow fault = mapper.lockFault(faultId);
        if (fault == null) throw missing("FAULT_NOT_FOUND");
        if (!"OPEN".equals(fault.status)) {
            throw Api.conflict("CASE_STATE_CONFLICT", "报障已处理");
        }
        HumanCaseRow reviewCase = requireLockedCase(fault.caseId);
        if (!"PAUSED".equals(reviewCase.status)) {
            throw Api.conflict("CASE_STATE_CONFLICT", "案件已不在暂停状态");
        }
        VideoRow video = activeVideo(reviewCase);
        if (!storage.exists(video.objectKey)) {
            throw new Api.Problem(HttpStatus.SERVICE_UNAVAILABLE,
                    "DEPENDENCY_UNAVAILABLE", "原视频仍不可播放");
        }
        if (mapper.resolveFault(faultId, admin,
                input.resolution().trim()) != 1
                || mapper.releaseSlot(fault.assignmentId) != 1
                || mapper.resumeCase(reviewCase.id) != 1) {
            throw Api.conflict("CASE_STATE_CONFLICT", "案件状态已变化");
        }
        mapper.addAction(reviewCase.id, fault.assignmentId,
                admin, "FAULT_RESOLVED");
        return Map.of("faultId", String.valueOf(faultId),
                "caseStatus", reviewCase.pausedFromStatus,
                "assignmentStatus", "AVAILABLE");
    }

    @Transactional
    public Map<String, Object> submit(long assignmentId, long reviewer,
                                       Submission input) {
        String requestId = requireRequestId(input == null
                ? null : input.clientRequestId());
        validateSubmission(input);
        String operation = "DECISION:" + assignmentId;
        Map<String, Object> cached = beginRequest(reviewer, requestId,
                operation, Map.of("assignmentId", assignmentId,
                        "submission", input));
        if (cached != null) return cached;

        HumanAssignmentRow preflight = mapper.assignment(assignmentId);
        if (preflight == null) throw missing("ASSIGNMENT_NOT_FOUND");
        HumanCaseRow reviewCase = requireLockedCase(preflight.caseId);
        HumanAssignmentRow slot = requireLockedAssignment(assignmentId);
        VideoRow video = activeVideo(reviewCase);
        if (!reviewerEquals(slot, reviewer)) {
            throw missing("ASSIGNMENT_NOT_FOUND");
        }
        if (!"CLAIMED".equals(slot.status)) {
            throw Api.conflict("ASSIGNMENT_STATE_CONFLICT", "席位已提交或失效");
        }
        if (slot.leaseUntil.isBefore(Instant.now())) {
            throw Api.conflict("LEASE_EXPIRED", "领取已过期");
        }
        if (!slot.version.equals(input.assignmentVersion())) {
            throw Api.conflict("VERSION_CONFLICT", "席位版本已变化");
        }
        if (!reviewCase.videoVersion.equals(input.videoVersion())) {
            throw Api.conflict("VERSION_CONFLICT", "视频版本已变化");
        }
        if ((slot.slot <= 3 && !Set.of("INITIAL_PENDING",
                "INITIAL_IN_PROGRESS").contains(reviewCase.status))
                || (slot.slot == 4 && !"ARBITRATION_IN_PROGRESS"
                    .equals(reviewCase.status))) {
            throw Api.conflict("CASE_STATE_CONFLICT", "案件阶段已变化");
        }
        validateEvidence(input.evidence(), reviewCase, video);
        if (mapper.submitSlot(slot.id, reviewer, slot.version) != 1) {
            throw Api.conflict("VERSION_CONFLICT", "席位版本已变化");
        }
        HumanVoteRow vote = new HumanVoteRow();
        vote.caseId = reviewCase.id;
        vote.assignmentId = slot.id;
        vote.slot = slot.slot;
        vote.reviewerId = reviewer;
        vote.decision = input.decision();
        vote.checkedCategories = encode(input.checkedCategories());
        vote.reasonCode = blankToNull(input.reasonCode());
        vote.reason = blankToNull(input.reason());
        vote.evidence = encode(input.evidence());
        mapper.addVote(vote);
        mapper.addAction(reviewCase.id, slot.id, reviewer, "VOTE_SUBMITTED");

        List<HumanVoteRow> votes = mapper.votesForDecision(reviewCase.id);
        if (slot.slot == 4) {
            finalizeCase(reviewCase, video, votes,
                    vote.decision, "ARBITRATOR", vote);
        } else if (votes.size() == 3) {
            boolean unanimous = votes.stream().allMatch(item ->
                    item.decision.equals(vote.decision));
            if (unanimous) {
                finalizeCase(reviewCase, video, votes,
                        vote.decision, "UNANIMOUS", vote);
            } else {
                mapper.addSlot(reviewCase.id, 4);
                if (mapper.changeStatus(reviewCase.id,
                        reviewCase.status, "ARBITRATION_PENDING") != 1) {
                    throw Api.conflict("CASE_STATE_CONFLICT", "案件状态已变化");
                }
                mapper.addAction(reviewCase.id, null, null,
                        "ARBITRATION_QUEUED");
            }
        }
        HumanCaseRow updated = mapper.byId(reviewCase.id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("voteId", String.valueOf(vote.id));
        result.put("assignmentStatus", "SUBMITTED");
        result.put("caseStatus", updated.status);
        result.put("finalDecision", Set.of("PUBLISHED", "REJECTED")
                .contains(updated.status) ? vote.decision : null);
        result.put("videoStatus", Set.of("PUBLISHED", "REJECTED")
                .contains(updated.status) ? updated.status : video.status);
        finishRequest(reviewer, requestId, result);
        return result;
    }

    private void finalizeCase(HumanCaseRow reviewCase, VideoRow video,
            List<HumanVoteRow> votes, String decision, String decidedBy,
            HumanVoteRow decisiveVote) {
        String videoStatus = "PASS".equals(decision)
                ? "PUBLISHED" : "REJECTED";
        if (videos.finalizeReview(video.id, reviewCase.videoVersion,
                videoStatus) != 1) {
            throw Api.conflict("VERSION_CONFLICT", "视频状态或版本已变化");
        }
        HumanDecisionRow finalDecision = new HumanDecisionRow();
        finalDecision.caseId = reviewCase.id;
        finalDecision.videoId = video.id;
        finalDecision.videoVersion = reviewCase.videoVersion;
        finalDecision.decision = decision;
        finalDecision.decidedBy = decidedBy;
        finalDecision.voteIds = encode(votes.stream()
                .map(item -> String.valueOf(item.id)).toList());
        finalDecision.publicReasonCode = "REJECT".equals(decision)
                ? decisiveVote.reasonCode : null;
        finalDecision.publicReason = "REJECT".equals(decision)
                ? publicReason(decisiveVote.reasonCode) : null;
        finalDecision.publishedAt = "PASS".equals(decision)
                ? Instant.now() : null;
        mapper.addDecision(finalDecision);
        if (mapper.finishCase(reviewCase.id, reviewCase.status,
                videoStatus, finalDecision.id) != 1) {
            throw Api.conflict("CASE_STATE_CONFLICT", "案件状态已变化");
        }
        events.add("REVIEW_FINALIZED:" + finalDecision.id,
                "REVIEW_FINALIZED", video.id, reviewCase.taskId, 0, 0);
        mapper.addAction(reviewCase.id, null, null,
                "PASS".equals(decision) ? "PUBLISHED" : "REJECTED");
    }

    private static String publicReason(String code) {
        return switch (code) {
            case "SEXUAL_CONTENT" -> "视频包含不符合规范的色情或性感内容";
            case "VIOLENCE_POLITICS" -> "视频包含不符合规范的暴恐涉政内容";
            case "AD_DIVERSION" -> "视频包含不符合规范的广告引流内容";
            case "BAD_VISUAL" -> "视频包含不符合规范的不良画面";
            default -> "视频内容不符合平台审核规范";
        };
    }

    private void validateEvidence(List<EvidenceInput> evidence,
            HumanCaseRow reviewCase, VideoRow video) {
        String analysisId = analysis.analysisId(reviewCase.taskId,
                reviewCase.videoVersion);
        for (EvidenceInput item : evidence) {
            if (item == null || item.startMs() == null || item.endMs() == null
                    || item.startMs() < 0 || item.endMs() <= item.startMs()
                    || item.endMs() > video.durationMs
                    || item.category() == null
                    || !CATEGORIES.contains(item.category())
                    || item.note() == null || item.note().isBlank()
                    || item.note().length() > 300) {
                throw Api.bad("VALIDATION_FAILED", "证据片段无效");
            }
            if (item.analysisEvidenceId() != null) {
                long id;
                try {
                    id = Long.parseLong(item.analysisEvidenceId());
                } catch (NumberFormatException invalid) {
                    throw Api.bad("VALIDATION_FAILED", "证据 ID 无效");
                }
                if (analysisId == null || !analysis.hasEvidence(
                        Long.parseLong(analysisId), id)) {
                    throw Api.bad("VALIDATION_FAILED", "证据不属于此视频版本");
                }
            }
        }
    }

    private static void validateSubmission(Submission input) {
        if (input == null || input.assignmentVersion() == null
                || input.assignmentVersion() < 0 || input.videoVersion() == null
                || input.videoVersion() < 0
                || (!"PASS".equals(input.decision())
                    && !"REJECT".equals(input.decision()))
                || input.checkedCategories() == null
                || input.checkedCategories().size() != 4
                || input.checkedCategories().stream().anyMatch(
                    item -> item == null || !CATEGORIES.contains(item))
                || !Set.copyOf(input.checkedCategories()).equals(CATEGORIES)
                || input.evidence() == null || input.evidence().size() > 20) {
            throw Api.bad("VALIDATION_FAILED", "审核决定参数无效");
        }
        if ("REJECT".equals(input.decision())
                && (input.reasonCode() == null
                    || !REASON_CODES.contains(input.reasonCode())
                    || input.reason() == null
                    || input.reason().trim().isEmpty()
                    || input.reason().trim().length() > 500
                    || input.evidence().isEmpty())) {
            throw Api.bad("VALIDATION_FAILED", "驳回须说明原因和证据");
        }
        if (input.reason() != null && input.reason().length() > 500) {
            throw Api.bad("VALIDATION_FAILED", "理由过长");
        }
        if (input.reasonCode() != null
                && !input.reasonCode().isBlank()
                && !REASON_CODES.contains(input.reasonCode())) {
            throw Api.bad("VALIDATION_FAILED", "原因类别无效");
        }
    }

    private HumanCaseRow requireLockedCase(long caseId) {
        HumanCaseRow row = mapper.lockCase(caseId);
        if (row == null || caseId < 1) throw missing("CASE_NOT_FOUND");
        return row;
    }

    private HumanAssignmentRow requireLockedAssignment(long assignmentId) {
        HumanAssignmentRow row = mapper.lockAssignment(assignmentId);
        if (row == null || assignmentId < 1) {
            throw missing("ASSIGNMENT_NOT_FOUND");
        }
        return row;
    }

    private VideoRow activeVideo(HumanCaseRow reviewCase) {
        VideoRow video = videos.selectById(reviewCase.videoId);
        if (video == null || !"PENDING_REVIEW".equals(video.status)
                || !reviewCase.videoVersion.equals(video.version)) {
            throw Api.conflict("CASE_STATE_CONFLICT", "视频已不可审核");
        }
        return video;
    }

    private static boolean reviewerEquals(HumanAssignmentRow slot,
                                           long reviewer) {
        return slot.reviewerId != null && slot.reviewerId == reviewer;
    }

    private static Api.Problem missing(String code) {
        return new Api.Problem(HttpStatus.NOT_FOUND, code, "资源不存在");
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String requireRequestId(String value) {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.toString().equalsIgnoreCase(value)) return value;
        } catch (Exception ignored) { }
        throw Api.bad("VALIDATION_FAILED", "clientRequestId 必须是 UUID");
    }

    private Map<String, Object> beginRequest(long actor, String requestId,
            String operation, Object payload) {
        String hash = hash(encode(payload));
        mapper.beginRequest(actor, requestId, operation, hash);
        HumanRequestRow stored = mapper.request(actor, requestId);
        if (stored == null || !operation.equals(stored.operation)
                || !hash.equals(stored.payloadHash)) {
            throw Api.conflict("IDEMPOTENCY_CONFLICT", "请求 ID 已用于其他内容");
        }
        if (stored.responseJson == null) return null;
        return decodeMap(stored.responseJson);
    }

    private void finishRequest(long actor, String requestId,
                                Map<String, Object> response) {
        mapper.finishRequest(actor, requestId, encode(response));
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    private Map<String, Object> decodeMap(String value) {
        try {
            return json.readValue(value,
                    new TypeReference<Map<String, Object>>() { });
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    private Object decode(String value) {
        try {
            return json.readValue(value, Object.class);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    private Map<String, Object> assignmentMap(HumanAssignmentRow row) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("assignmentId", String.valueOf(row.id));
        result.put("caseId", String.valueOf(row.caseId));
        result.put("slot", row.slot);
        result.put("reviewerId", row.reviewerId == null
                ? null : String.valueOf(row.reviewerId));
        result.put("assignmentStatus", row.status);
        result.put("version", row.version);
        result.put("leaseUntil", row.leaseUntil);
        return result;
    }

    public Map<String, Object> queue(String queue, int page, int size,
                                      long reviewer) {
        checkPage(page, size);
        if (!"INITIAL".equals(queue) && !"ARBITRATION".equals(queue)) {
            throw Api.bad("VALIDATION_FAILED", "队列类型无效");
        }
        List<Map<String, Object>> items = mapper.queue(queue, reviewer,
                (page - 1) * size, size).stream()
                .map(this::caseSummary).toList();
        return pageResult(items, page, size,
                mapper.queueCount(queue, reviewer));
    }

    public Map<String, Object> mine(String status, int page, int size,
                                     long reviewer) {
        checkPage(page, size);
        if (!"CLAIMED".equals(status) && !"SUBMITTED".equals(status)) {
            throw Api.bad("VALIDATION_FAILED", "席位状态无效");
        }
        List<Map<String, Object>> items = mapper.mine(reviewer, status,
                (page - 1) * size, size).stream().map(slot -> {
            Map<String, Object> item = assignmentMap(slot);
            HumanCaseRow reviewCase = mapper.byId(slot.caseId);
            item.put("videoId", String.valueOf(reviewCase.videoId));
            item.put("videoVersion", reviewCase.videoVersion);
            item.put("caseStatus", reviewCase.status);
            return item;
        }).toList();
        return pageResult(items, page, size,
                mapper.mineCount(reviewer, status));
    }

    private Map<String, Object> caseSummary(HumanCaseRow row) {
        VideoRow video = videos.selectById(row.videoId);
        long available = mapper.slots(row.id).stream().filter(slot ->
                "AVAILABLE".equals(slot.status)
                || ("CLAIMED".equals(slot.status)
                    && slot.leaseUntil.isBefore(Instant.now()))).count();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("caseId", String.valueOf(row.id));
        result.put("videoId", String.valueOf(row.videoId));
        result.put("videoVersion", row.videoVersion);
        result.put("caseStatus", row.status);
        result.put("phase", phase("PAUSED".equals(row.status)
                ? row.pausedFromStatus : row.status));
        result.put("durationMs", video.durationMs);
        result.put("availableSlots", available);
        result.put("createdAt", row.createdAt);
        return result;
    }

    public Map<String, Object> detail(long caseId, long viewer,
                                       boolean admin) {
        HumanCaseRow reviewCase = requireCase(caseId);
        HumanAssignmentRow assignment = mapper.activeAssignment(caseId,
                viewer);
        if (!admin && assignment == null
                && mapper.voteByReviewer(caseId, viewer) == null) {
            throw missing("CASE_NOT_FOUND");
        }
        VideoRow video = videos.selectById(reviewCase.videoId);
        if (video == null || "DELETED".equals(video.status)) {
            throw missing("CASE_NOT_FOUND");
        }
        if (!storage.exists(video.objectKey)) {
            throw new Api.Problem(HttpStatus.SERVICE_UNAVAILABLE,
                    "DEPENDENCY_UNAVAILABLE", "原视频暂不可播放");
        }
        String analysisId = analysis.analysisId(reviewCase.taskId,
                reviewCase.videoVersion);
        String agentId = agent.reviewId(reviewCase.taskId);
        Object agentRecommendation = null;
        if (agentId != null) {
            agentRecommendation = agent.summary(Long.parseLong(agentId))
                    .get("recommendation");
        }
        List<Map<String, Object>> timeline = List.of();
        boolean timelineTruncated = false;
        if (analysisId != null) {
            Map<String, Object> page = analysis.candidates(
                    Long.parseLong(analysisId), 1, 100, null);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> candidates =
                    (List<Map<String, Object>>) page.get("items");
            timeline = candidates;
            timelineTruncated = ((Number) page.get("total")).longValue()
                    > candidates.size();
        }
        Map<String, Object> result = caseSummary(reviewCase);
        result.put("taskId", String.valueOf(reviewCase.taskId));
        result.put("assignment", assignment == null ? null
                : assignmentMap(assignment));
        result.put("playbackUrl", storage.readUrl(video.objectKey));
        result.put("playbackExpiresAt", Instant.now().plusSeconds(600));
        result.put("checklist", CATEGORIES.stream().sorted().toList());
        result.put("analysisTaskId", analysisId);
        result.put("agentReviewId", agentId);
        result.put("agentRecommendation", agentRecommendation);
        result.put("unprocessedRanges", analysis.unprocessedRanges(
                reviewCase.taskId, reviewCase.videoVersion,
                video.durationMs));
        result.put("evidenceTimeline", timeline);
        result.put("timelineTruncated", timelineTruncated);
        if (admin || assignment != null && assignment.slot == 4) {
            result.put("priorVotes", priorVotesInternal(caseId));
        }
        return result;
    }

    public Map<String, Object> priorVotes(long caseId, long viewer,
                                           boolean admin) {
        HumanCaseRow reviewCase = requireCase(caseId);
        HumanAssignmentRow slot = mapper.activeAssignment(caseId, viewer);
        if (!admin && (slot == null || slot.slot != 4)) {
            throw missing("CASE_NOT_FOUND");
        }
        if (!Set.of("ARBITRATION_PENDING", "ARBITRATION_IN_PROGRESS",
                "PUBLISHED", "REJECTED").contains(reviewCase.status)) {
            throw Api.conflict("RESULT_NOT_READY", "前三票尚未齐全");
        }
        return Map.of("items", priorVotesInternal(caseId));
    }

    private List<Map<String, Object>> priorVotesInternal(long caseId) {
        return mapper.votes(caseId).stream().filter(item -> item.slot <= 3)
                .map(this::voteMap).toList();
    }

    private Map<String, Object> voteMap(HumanVoteRow vote) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("voteId", String.valueOf(vote.id));
        result.put("slot", vote.slot);
        result.put("decision", vote.decision);
        result.put("reasonCode", vote.reasonCode);
        result.put("reason", vote.reason);
        result.put("evidence", decode(vote.evidence));
        result.put("submittedAt", vote.submittedAt);
        return result;
    }

    public Map<String, Object> result(long caseId) {
        HumanCaseRow reviewCase = requireCase(caseId);
        HumanDecisionRow decision = mapper.decision(caseId);
        if (decision == null) {
            throw Api.conflict("RESULT_NOT_READY", "审核尚未结束");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("caseId", String.valueOf(caseId));
        result.put("videoId", String.valueOf(reviewCase.videoId));
        result.put("videoVersion", reviewCase.videoVersion);
        result.put("decision", decision.decision);
        result.put("decidedBy", decision.decidedBy);
        result.put("voteIds", decode(decision.voteIds));
        result.put("votes", mapper.votes(caseId).stream()
                .map(this::voteMap).toList());
        result.put("publicReasonCode", decision.publicReasonCode);
        result.put("publicReason", decision.publicReason);
        result.put("videoStatus", reviewCase.status);
        result.put("publishedAt", decision.publishedAt);
        result.put("decidedAt", decision.decidedAt);
        return result;
    }

    public Map<String, Object> ownerResult(long videoId, long owner) {
        VideoRow video = videos.owned(videoId, owner);
        if (video == null) throw missing("VIDEO_NOT_FOUND");
        HumanCaseRow reviewCase = mapper.byVideo(videoId);
        HumanDecisionRow decision = reviewCase == null ? null
                : mapper.decision(reviewCase.id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("videoId", String.valueOf(videoId));
        result.put("reviewStatus", reviewCase == null
                ? "ANALYZING" : reviewCase.status);
        result.put("decision", decision == null ? null : decision.decision);
        result.put("publicReasonCode", decision == null
                ? null : decision.publicReasonCode);
        result.put("publicReason", decision == null
                ? null : decision.publicReason);
        result.put("publishedAt", decision == null
                ? null : decision.publishedAt);
        return result;
    }

    public Map<String, Object> publicPlayback(long videoId) {
        VideoRow video = videos.selectById(videoId);
        if (video == null || !"PUBLISHED".equals(video.status)) {
            throw missing("VIDEO_NOT_FOUND");
        }
        if (!storage.exists(video.objectKey)) {
            throw new Api.Problem(HttpStatus.SERVICE_UNAVAILABLE,
                    "DEPENDENCY_UNAVAILABLE", "视频暂不可播放");
        }
        return Map.of("videoId", String.valueOf(videoId),
                "url", storage.readUrl(video.objectKey,
                        Duration.ofMinutes(5)),
                "expiresAt", Instant.now().plus(Duration.ofMinutes(5)));
    }

    @Transactional
    public void recordNotification(long videoId) {
        HumanCaseRow reviewCase = mapper.byVideo(videoId);
        if (reviewCase == null) return;
        HumanDecisionRow decision = mapper.decision(reviewCase.id);
        VideoRow video = videos.selectById(videoId);
        if (decision == null || video == null) return;
        mapper.addNotification(decision.id, video.ownerId,
                videoId, decision.decision);
    }

    public Map<String, Object> notifications(long owner, int page, int size) {
        checkPage(page, size);
        List<Map<String, Object>> items = mapper.notifications(owner,
                (page - 1) * size, size).stream().map(row ->
                Map.<String, Object>of(
                        "notificationId", String.valueOf(row.id),
                        "videoId", String.valueOf(row.videoId),
                        "decision", row.decision,
                        "createdAt", row.createdAt)).toList();
        return pageResult(items, page, size,
                mapper.notificationCount(owner));
    }

    @Transactional
    public void reconcile() {
        for (HumanCaseRow row : mapper.invalidCases()) {
            if (mapper.cancelCase(row.id) == 1) {
                mapper.addAction(row.id, null, null, "CANCELLED");
            }
        }
        for (Long taskId : mapper.eligibleTasks()) {
            ensureCase(tasks.byId(taskId));
        }
    }

    private HumanCaseRow requireCase(long caseId) {
        HumanCaseRow row = mapper.byId(caseId);
        if (row == null || caseId < 1) throw missing("CASE_NOT_FOUND");
        return row;
    }

    private static String phase(String status) {
        return status != null && status.startsWith("ARBITRATION")
                ? "ARBITRATION" : "INITIAL";
    }

    private static void checkPage(int page, int size) {
        if (page < 1 || page > 10000 || size < 1 || size > 100) {
            throw Api.bad("VALIDATION_FAILED", "分页参数无效");
        }
    }

    private static Map<String, Object> pageResult(
            List<Map<String, Object>> items, int page, int size, long total) {
        return Map.of("items", items, "page", page,
                "pageSize", size, "total", total);
    }
}
