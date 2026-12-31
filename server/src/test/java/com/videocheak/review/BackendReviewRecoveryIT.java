package com.videocheak.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** Real MySQL lease and retry checks; the test transaction rolls back its fixture. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "spring.rabbitmq.listener.simple.auto-startup=false")
class BackendReviewRecoveryIT {
    @Autowired VideoMapper videos;
    @Autowired ReviewTaskService service;
    @Autowired ReviewTaskMapper tasks;
    @Autowired ReviewRecovery recovery;
    @Autowired JdbcTemplate jdbc;

    @Test
    @Transactional
    void duplicateReadyAndExpiredWorkerDoNotDuplicateTasksOrResults() {
        VideoRow video = new VideoRow();
        video.ownerId = 1L;
        video.uploadId = UUID.randomUUID().toString();
        video.fileName = "backend-recovery-fixture.mp4";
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

        service.onVideoReady(video.id);
        service.onVideoReady(video.id);
        ReviewTaskRow task = tasks.byVideo(video.id);
        assertNotNull(task);
        assertEquals(1, count("SELECT COUNT(*) FROM review_tasks WHERE video_id=?", video.id));
        assertEquals(1, count("SELECT COUNT(*) FROM media_events WHERE event_key=?",
                "TASK_RUN:" + task.id + ":0:0"));

        String firstToken = service.claim(task.id, 0, 0);
        assertNotNull(firstToken);
        assertNull(service.claim(task.id, 0, 0));
        jdbc.update("UPDATE review_tasks SET lease_until=UTC_TIMESTAMP(3) - "
                + "INTERVAL 1 SECOND WHERE id=?", task.id);
        assertNotNull(tasks.expiredLease(task.id));
        assertEquals(1, tasks.renew(task.id, firstToken,
                Instant.now().plusSeconds(300)));
        assertEquals(0, tasks.failExpired(task.id, firstToken,
                "RETRY_WAIT", "WORKER_TIMEOUT", Instant.now().plusSeconds(60)));
        assertEquals("RUNNING", tasks.byId(task.id).status);
        jdbc.update("UPDATE review_tasks SET lease_until=UTC_TIMESTAMP(3) - "
                + "INTERVAL 1 SECOND WHERE id=?", task.id);
        recovery.recover();

        ReviewTaskRow waiting = tasks.byId(task.id);
        assertEquals("RETRY_WAIT", waiting.status);
        assertEquals("WORKER_TIMEOUT", waiting.failureCode);
        assertEquals(1, waiting.attempts);
        service.succeed(task.id, firstToken);
        assertEquals("RETRY_WAIT", tasks.byId(task.id).status);

        service.requeue(waiting);
        service.requeue(waiting);
        assertEquals("QUEUED", tasks.byId(task.id).status);
        assertEquals(1, count("SELECT COUNT(*) FROM media_events WHERE event_key=?",
                "TASK_RUN:" + task.id + ":0:1"));
        assertNull(service.claim(task.id, 0, 0));

        String secondToken = service.claim(task.id, 0, 1);
        assertNotNull(secondToken);
        service.fail(task.id, secondToken, "TEST_DEPENDENCY_DOWN");
        service.requeue(tasks.byId(task.id));
        String thirdToken = service.claim(task.id, 0, 2);
        assertNotNull(thirdToken);
        service.fail(task.id, thirdToken, "TEST_DEPENDENCY_DOWN");
        assertEquals("FAILED", tasks.byId(task.id).status);
        assertEquals(3, tasks.byId(task.id).attempts);
        assertEquals(1, count("SELECT COUNT(*) FROM media_events WHERE event_key=?",
                "TASK_FAILED:" + task.id + ":0"));
    }

    private int count(String sql, Object value) {
        return jdbc.queryForObject(sql, Integer.class, value);
    }
}
