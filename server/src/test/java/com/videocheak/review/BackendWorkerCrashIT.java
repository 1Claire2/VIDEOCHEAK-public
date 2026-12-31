package com.videocheak.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendWorkerCrashIT {
    @Autowired VideoMapper videos;
    @Autowired ReviewTaskMapper tasks;
    @Autowired ReviewTaskService service;
    @Autowired ReviewStageMapper stages;
    @Autowired ReviewRecovery recovery;
    @Autowired JdbcTemplate jdbc;

    @Test
    void killedClaimingJvmIsRecoveredWithoutOldTokenCompleting() throws Exception {
        Fixture fixture = fixture();
        Process child = null;
        try {
            Path java = Path.of(System.getProperty("java.home"), "bin", "java.exe");
            child = new ProcessBuilder(java.toString(), "-cp",
                    System.getProperty("java.class.path"),
                    BackendCrashClaimChild.class.getName(),
                    String.valueOf(fixture.taskId))
                    .redirectErrorStream(true).start();
            Process running = child;
            CompletableFuture<String> claimed = CompletableFuture.supplyAsync(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        running.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith("BACKEND_CRASH_CLAIMED:")) {
                            return line.substring("BACKEND_CRASH_CLAIMED:".length());
                        }
                    }
                    throw new IllegalStateException("Child exited before claim, code="
                            + running.exitValue());
                } catch (Exception error) {
                    throw new IllegalStateException(error);
                }
            });
            String oldToken = claimed.get(30, TimeUnit.SECONDS);
            assertEquals("RUNNING", tasks.byId(fixture.taskId).status);
            child.destroyForcibly();
            assertTrue(child.waitFor(10, TimeUnit.SECONDS));
            assertFalse(child.isAlive());

            jdbc.update("UPDATE review_tasks SET lease_until=UTC_TIMESTAMP(3) "
                    + "- INTERVAL 1 SECOND WHERE id=?", fixture.taskId);
            recovery.recoverExpiredTask(fixture.taskId);
            ReviewTaskRow waiting = tasks.byId(fixture.taskId);
            assertEquals("RETRY_WAIT", waiting.status);
            assertEquals("WORKER_TIMEOUT", waiting.failureCode);
            assertEquals(1, waiting.attempts);
            service.succeed(fixture.taskId, oldToken);
            assertEquals("RETRY_WAIT", tasks.byId(fixture.taskId).status);

            service.requeue(waiting);
            String newToken = service.claim(fixture.taskId, 0, 1);
            assertNotNull(newToken);
            service.succeed(fixture.taskId, oldToken);
            assertEquals("RUNNING", tasks.byId(fixture.taskId).status);
            service.fail(fixture.taskId, newToken, "TEST_STOP");
            assertNull(tasks.byId(fixture.taskId).executionToken);
            assertEquals(2, tasks.byId(fixture.taskId).attempts);
        } finally {
            if (child != null && child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(10, TimeUnit.SECONDS);
            }
            cleanup(fixture);
        }
    }

    private Fixture fixture() {
        VideoRow video = new VideoRow();
        video.ownerId = 1L;
        video.uploadId = UUID.randomUUID().toString();
        video.fileName = "backend-worker-crash.mp4";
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
        task.status = "QUEUED";
        task.currentStage = "MEDIA_CHECK";
        task.attempts = 0;
        task.maxAttempts = 3;
        task.generation = 0;
        task.version = 0;
        task.createdAt = Instant.now();
        task.updatedAt = task.createdAt;
        assertEquals(1, tasks.insert(task));
        stages.add(task.id);
        return new Fixture(video.id, task.id);
    }

    private void cleanup(Fixture fixture) {
        jdbc.update("DELETE FROM media_events WHERE video_id=?", fixture.videoId);
        jdbc.update("DELETE FROM review_task_actions WHERE task_id=?", fixture.taskId);
        jdbc.update("DELETE FROM review_task_stages WHERE task_id=?", fixture.taskId);
        jdbc.update("DELETE FROM review_tasks WHERE id=?", fixture.taskId);
        jdbc.update("DELETE FROM videos WHERE id=?", fixture.videoId);
    }

    private record Fixture(long videoId, long taskId) { }
}
