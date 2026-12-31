package com.videocheak.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** Run only with the dedicated container created by run-backend-minio-outage.ps1. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendMinioOutageIT {
    @Autowired MediaStorage storage;
    @Autowired MediaWorker worker;
    @Autowired UploadMapper uploads;
    @Autowired JdbcTemplate jdbc;

    @Test
    @Transactional
    void stoppedMinioDefersCleanupAndRestartCompletesIt() throws Exception {
        String container = System.getenv("TEST_MINIO_CONTAINER");
        if (container == null || !container.matches("vc-backend-fault-[a-f0-9]{12}")) {
            throw new IllegalStateException("Dedicated test container is required");
        }
        String uploadId = UUID.randomUUID().toString();
        String key = "original/1/" + uploadId;
        String seed = storage.start(key + "-seed", "video/mp4");
        storage.abort(key + "-seed", seed);
        storage.putEvidence(key, "invalid media".getBytes(StandardCharsets.UTF_8),
                "video/mp4");

        UploadRow row = new UploadRow();
        row.id = uploadId;
        row.ownerId = 1L;
        row.clientRequestId = UUID.randomUUID().toString();
        row.fileName = "backend-minio-outage.mp4";
        row.contentType = "video/mp4";
        row.sizeBytes = 13L;
        row.partSizeBytes = 5L * 1024 * 1024;
        row.partCount = 1;
        row.objectKey = key;
        row.status = "FAILED";
        row.failureCode = "MEDIA_INVALID";
        row.attempts = 1;
        row.createdAt = Instant.now();
        row.updatedAt = row.createdAt;
        row.expiresAt = row.createdAt.plus(Duration.ofHours(24));
        row.cleanupDueAt = row.createdAt.minusSeconds(1);
        row.cleanupAttempts = 0;
        assertEquals(1, uploads.insert(row));

        boolean stopped = false;
        try {
            docker("stop", container);
            stopped = true;
            worker.cleanFailedOriginal(uploadId);
            UploadRow waiting = uploads.byId(uploadId);
            assertEquals("FAILED", waiting.status);
            assertEquals("MEDIA_INVALID", waiting.failureCode);
            assertEquals("OBJECT_STORAGE_UNAVAILABLE", waiting.cleanupFailureCode);
            assertEquals(1, waiting.cleanupAttempts);
            assertNull(waiting.cleanupCompletedAt);

            docker("start", container);
            stopped = false;
            for (int i = 0; i < 40; i++) {
                try {
                    if (storage.exists(key)) break;
                } catch (Exception unavailable) { }
                Thread.sleep(250);
            }
            assertTrue(storage.exists(key));
            jdbc.update("UPDATE video_uploads SET cleanup_due_at="
                    + "UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE id=?", uploadId);
            worker.cleanFailedOriginal(uploadId);
            UploadRow cleaned = uploads.byId(uploadId);
            assertNotNull(cleaned.cleanupCompletedAt);
            assertNull(cleaned.cleanupFailureCode);
            assertEquals(2, cleaned.cleanupAttempts);
            assertFalse(storage.exists(key));
        } finally {
            if (stopped) docker("start", container);
            try {
                storage.delete(key);
            } catch (Exception unavailable) {
                // The wrapper removes this entire disposable container.
            }
        }
    }

    private static void docker(String operation, String container) throws Exception {
        Process process = new ProcessBuilder("docker", operation, container)
                .redirectErrorStream(true).start();
        if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
                || process.exitValue() != 0) {
            throw new IllegalStateException("Docker " + operation + " failed");
        }
    }
}
