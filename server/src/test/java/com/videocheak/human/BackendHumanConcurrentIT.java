package com.videocheak.human;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** Separate committed transactions race on the last two votes. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendHumanConcurrentIT {
    private static final List<String> CATEGORIES = List.of(
            "SEXUAL_CONTENT", "VIOLENCE_POLITICS", "AD_DIVERSION", "BAD_VISUAL");

    @Autowired VideoMapper videos;
    @Autowired ReviewTaskMapper tasks;
    @Autowired ReviewStageMapper stages;
    @Autowired HumanReviewService human;
    @Autowired HumanReviewMapper rows;
    @Autowired JdbcTemplate jdbc;

    @Test
    void twoFinalVotesPublishOnlyOnce() throws Exception {
        Fixture fixture = fixture();
        try {
            vote(fixture.caseId, fixture.reviewerBase);
            Claim second = claim(fixture.caseId, fixture.reviewerBase + 1);
            Claim third = claim(fixture.caseId, fixture.reviewerBase + 2);
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
                Future<Map<String, Object>> left = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return submit(second);
                });
                Future<Map<String, Object>> right = pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return submit(third);
                });
                org.junit.jupiter.api.Assertions.assertTrue(ready.await(10, TimeUnit.SECONDS));
                go.countDown();
                Map<String, Object> leftResult = left.get(20, TimeUnit.SECONDS);
                Map<String, Object> rightResult = right.get(20, TimeUnit.SECONDS);
                assertEquals(3, count("human_review_votes", "case_id", fixture.caseId),
                        "vote results: " + leftResult + " / " + rightResult);
            }
            assertEquals("PUBLISHED", rows.byId(fixture.caseId).status);
            assertEquals("PUBLISHED", videos.selectById(fixture.videoId).status);
            assertEquals(3, count("human_review_votes", "case_id", fixture.caseId));
            assertEquals(1, count("human_review_decisions", "case_id", fixture.caseId));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM media_events "
                    + "WHERE event_type='REVIEW_FINALIZED' AND video_id=?",
                    Integer.class, fixture.videoId));
        } finally {
            cleanup(fixture);
        }
    }

    private void vote(long caseId, long reviewer) {
        submit(claim(caseId, reviewer));
    }

    private Claim claim(long caseId, long reviewer) {
        HumanReviewService.ClaimResult result = human.claim(caseId, reviewer,
                new HumanReviewService.ClaimInput(UUID.randomUUID().toString()));
        return new Claim(Long.parseLong(result.data().get("assignmentId").toString()),
                reviewer, (int) result.data().get("version"));
    }

    private Map<String, Object> submit(Claim claim) {
        return human.submit(claim.assignmentId, claim.reviewer,
                new HumanReviewService.Submission(UUID.randomUUID().toString(),
                        claim.version, 0, "PASS", CATEGORIES, null, null, List.of()));
    }

    private Fixture fixture() {
        VideoRow video = new VideoRow();
        video.ownerId = 1L;
        video.uploadId = UUID.randomUUID().toString();
        video.fileName = "backend-concurrent-fixture.mp4";
        video.objectKey = "backend-test/" + video.uploadId;
        video.sizeBytes = 1L;
        video.durationMs = 1000L;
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
        long reviewerBase = ThreadLocalRandom.current().nextLong(
                1_000_000_000L, 9_000_000_000L);
        return new Fixture(video.id, task.id, reviewCase.id, reviewerBase);
    }

    private int count(String table, String column, long id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE "
                + column + "=?", Integer.class, id);
    }

    private void cleanup(Fixture fixture) {
        jdbc.update("DELETE FROM human_review_requests WHERE actor_id IN (?,?,?)",
                fixture.reviewerBase, fixture.reviewerBase + 1,
                fixture.reviewerBase + 2);
        jdbc.update("DELETE FROM human_review_actions WHERE case_id=?", fixture.caseId);
        jdbc.update("DELETE FROM human_review_votes WHERE case_id=?", fixture.caseId);
        jdbc.update("DELETE FROM human_review_decisions WHERE case_id=?", fixture.caseId);
        jdbc.update("DELETE FROM human_review_assignments WHERE case_id=?", fixture.caseId);
        jdbc.update("DELETE FROM human_review_cases WHERE id=?", fixture.caseId);
        jdbc.update("DELETE FROM media_events WHERE video_id=?", fixture.videoId);
        jdbc.update("DELETE FROM review_task_stages WHERE task_id=?", fixture.taskId);
        jdbc.update("DELETE FROM review_tasks WHERE id=?", fixture.taskId);
        jdbc.update("DELETE FROM videos WHERE id=?", fixture.videoId);
    }

    private record Claim(long assignmentId, long reviewer, int version) { }
    private record Fixture(long videoId, long taskId, long caseId,
                           long reviewerBase) { }
}
