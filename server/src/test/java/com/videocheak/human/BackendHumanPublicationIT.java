package com.videocheak.human;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import com.videocheak.review.ReviewStageMapper;
import com.videocheak.review.ReviewTaskMapper;
import com.videocheak.review.ReviewTaskRow;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** Real MySQL vote and publication checks; each fixture is rolled back. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "spring.rabbitmq.listener.simple.auto-startup=false")
class BackendHumanPublicationIT {
    private static final List<String> CATEGORIES = List.of(
            "SEXUAL_CONTENT", "VIOLENCE_POLITICS", "AD_DIVERSION", "BAD_VISUAL");

    @Autowired VideoMapper videos;
    @Autowired ReviewTaskMapper tasks;
    @Autowired ReviewStageMapper stages;
    @Autowired HumanReviewService human;
    @Autowired HumanReviewMapper rows;
    @Autowired JdbcTemplate jdbc;

    @Test
    @Transactional
    void threeIndependentPassesPublishExactlyOnceAndReplayIsIdempotent() {
        Fixture fixture = fixture();
        Map<String, Object> first = submit(fixture.caseId, 801, "PASS");
        assertEquals("INITIAL_IN_PROGRESS", first.get("caseStatus"));
        assertEquals("PENDING_REVIEW", videos.selectById(fixture.videoId).status);
        submit(fixture.caseId, 802, "PASS");

        String requestId = UUID.randomUUID().toString();
        HumanReviewService.ClaimResult claim = human.claim(fixture.caseId, 803,
                new HumanReviewService.ClaimInput(UUID.randomUUID().toString()));
        long assignment = Long.parseLong(claim.data().get("assignmentId").toString());
        int version = (int) claim.data().get("version");
        HumanReviewService.Submission vote = submission(requestId, version, "PASS");
        Map<String, Object> published = human.submit(assignment, 803, vote);
        assertEquals("PUBLISHED", published.get("caseStatus"));
        assertEquals("PUBLISHED", videos.selectById(fixture.videoId).status);
        assertEquals(published, human.submit(assignment, 803, vote));
        assertEquals(3, count("SELECT COUNT(*) FROM human_review_votes WHERE case_id=?",
                fixture.caseId));
        assertEquals(1, count("SELECT COUNT(*) FROM human_review_decisions WHERE case_id=?",
                fixture.caseId));
        assertEquals(1, count("SELECT COUNT(*) FROM media_events WHERE event_type="
                + "'REVIEW_FINALIZED' AND video_id=?", fixture.videoId));
    }

    @Test
    @Transactional
    void splitVotesNeedFourthReviewerBeforePublishing() {
        Fixture fixture = fixture();
        submit(fixture.caseId, 811, "PASS");
        submit(fixture.caseId, 812, "REJECT");
        Map<String, Object> third = submit(fixture.caseId, 813, "PASS");
        assertEquals("ARBITRATION_PENDING", third.get("caseStatus"));
        assertEquals("PENDING_REVIEW", videos.selectById(fixture.videoId).status);
        assertEquals(0, count("SELECT COUNT(*) FROM human_review_decisions WHERE case_id=?",
                fixture.caseId));
        assertEquals(1, count("SELECT COUNT(*) FROM human_review_assignments "
                + "WHERE case_id=? AND slot=4", fixture.caseId));

        Map<String, Object> fourth = submit(fixture.caseId, 814, "PASS");
        assertEquals("PUBLISHED", fourth.get("caseStatus"));
        assertEquals(4, count("SELECT COUNT(*) FROM human_review_votes WHERE case_id=?",
                fixture.caseId));
        assertEquals(1, count("SELECT COUNT(*) FROM human_review_decisions WHERE case_id=?",
                fixture.caseId));
        assertEquals("ARBITRATOR", rows.decision(fixture.caseId).decidedBy);
    }

    private Map<String, Object> submit(long caseId, long reviewer, String decision) {
        HumanReviewService.ClaimResult claim = human.claim(caseId, reviewer,
                new HumanReviewService.ClaimInput(UUID.randomUUID().toString()));
        assertFalse(claim.data().isEmpty());
        long assignment = Long.parseLong(claim.data().get("assignmentId").toString());
        int version = (int) claim.data().get("version");
        return human.submit(assignment, reviewer,
                submission(UUID.randomUUID().toString(), version, decision));
    }

    private HumanReviewService.Submission submission(String requestId, int version,
                                                      String decision) {
        List<HumanReviewService.EvidenceInput> evidence = "REJECT".equals(decision)
                ? List.of(new HumanReviewService.EvidenceInput(
                        1000L, 2000L, "AD_DIVERSION", "人工测试证据", null))
                : List.of();
        return new HumanReviewService.Submission(requestId, version, 0,
                decision, CATEGORIES,
                "REJECT".equals(decision) ? "AD_DIVERSION" : null,
                "REJECT".equals(decision) ? "人工测试拒绝原因" : null,
                evidence);
    }

    private Fixture fixture() {
        VideoRow video = new VideoRow();
        video.ownerId = 1L;
        video.uploadId = UUID.randomUUID().toString();
        video.fileName = "backend-human-fixture.mp4";
        video.objectKey = "backend-test/" + video.uploadId;
        video.sizeBytes = 1L;
        video.durationMs = 100000L;
        video.formatName = "mp4";
        video.videoCodec = "mpeg4";
        video.audioTracks = "[]";
        video.version = 0;
        video.status = "PENDING_REVIEW";
        video.createdAt = Instant.now();
        assertEquals(1, videos.insert(video));

        ReviewTaskRow task = new ReviewTaskRow();
        task.videoId = video.id;
        task.videoVersion = 0;
        task.reviewRound = 1;
        task.ruleVersion = "v1";
        task.status = "SUCCEEDED";
        task.currentStage = "AGENT_REVIEW";
        task.attempts = 1;
        task.maxAttempts = 3;
        task.generation = 0;
        task.version = 1;
        task.createdAt = Instant.now();
        task.updatedAt = task.createdAt;
        assertEquals(1, tasks.insert(task));
        stages.add(task.id);
        stages.finish(task.id, "MEDIA_CHECK", "SUCCEEDED", null);
        human.ensureCase(task);
        HumanCaseRow reviewCase = rows.byTask(task.id);
        assertNotNull(reviewCase);
        return new Fixture(video.id, reviewCase.id);
    }

    private int count(String sql, Object value) {
        return jdbc.queryForObject(sql, Integer.class, value);
    }

    private record Fixture(long videoId, long caseId) { }
}
