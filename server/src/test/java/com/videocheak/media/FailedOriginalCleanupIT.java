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
import org.mybatis.spring.SqlSessionTemplate;

/** Real MySQL and MinIO cleanup check, using only a newly created test object. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "spring.rabbitmq.listener.simple.auto-startup=false")
class FailedOriginalCleanupIT {
    @Autowired UploadMapper uploads;
    @Autowired MediaStorage storage;
    @Autowired MediaWorker worker;
    @Autowired JdbcTemplate jdbc;
    @Autowired SqlSessionTemplate session;

    @Test
    @Transactional
    void retainsForTwentyFourHoursThenDeletesWithLeaseRecovery() {
        String uploadId = UUID.randomUUID().toString();
        String key = "original/1/" + uploadId;
        byte[] content = "invalid-test-media".getBytes(StandardCharsets.UTF_8);
        storage.putEvidence(key, content, "video/mp4");
        try {
            UploadRow row = new UploadRow();
            row.id = uploadId;
            row.ownerId = 1L;
            row.clientRequestId = UUID.randomUUID().toString();
            row.fileName = "failed-cleanup-fixture.mp4";
            row.contentType = "video/mp4";
            row.sizeBytes = (long) content.length;
            row.partSizeBytes = 5L * 1024 * 1024;
            row.partCount = 1;
            row.objectKey = key;
            row.status = "FAILED";
            row.failureCode = "MEDIA_INVALID";
            row.attempts = 1;
            row.createdAt = Instant.now();
            row.updatedAt = row.createdAt;
            row.expiresAt = row.createdAt.plus(Duration.ofHours(24));
            row.cleanupDueAt = row.createdAt.plus(Duration.ofHours(24));
            row.cleanupAttempts = 0;
            assertEquals(1, uploads.insert(row));

            worker.cleanFailedOriginals();
            assertTrue(storage.exists(key));
            assertNull(uploads.byId(uploadId).cleanupCompletedAt);

            jdbc.update("UPDATE video_uploads SET cleanup_due_at="
                    + "UTC_TIMESTAMP(3)-INTERVAL 1 SECOND, "
                    + "cleanup_lease_until=UTC_TIMESTAMP(3)+INTERVAL 1 HOUR, "
                    + "cleanup_token='stale-worker' WHERE id=?", uploadId);
            session.clearCache();
            worker.cleanFailedOriginals();
            assertTrue(storage.exists(key));

            jdbc.update("UPDATE video_uploads SET cleanup_lease_until="
                    + "UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE id=?", uploadId);
            session.clearCache();
            assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM video_uploads
                    WHERE id=? AND status='FAILED' AND video_id IS NULL
                      AND cleanup_completed_at IS NULL
                      AND cleanup_due_at<=UTC_TIMESTAMP(3)
                      AND cleanup_lease_until<UTC_TIMESTAMP(3)
                    """, Integer.class, uploadId));
            worker.cleanFailedOriginals();
            assertEquals(1, uploads.byId(uploadId).cleanupAttempts,
                    "Cleanup should claim the expired test lease");
            assertFalse(storage.exists(key));
            UploadRow cleaned = uploads.byId(uploadId);
            assertNotNull(cleaned.cleanupCompletedAt);
            assertNull(cleaned.cleanupDueAt);
            assertEquals(1, cleaned.cleanupAttempts);
            assertNull(cleaned.cleanupFailureCode);
            assertEquals(0, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM videos WHERE upload_id=?",
                    Integer.class, uploadId));
        } finally {
            storage.delete(key);
        }
    }

    @Test
    @Transactional
    void failedDeletionKeepsRecordAndFencesStaleWorker() {
        String uploadId = UUID.randomUUID().toString();
        UploadRow row = new UploadRow();
        row.id = uploadId;
        row.ownerId = 1L;
        row.clientRequestId = UUID.randomUUID().toString();
        row.fileName = "failed-cleanup-retry-fixture.mp4";
        row.contentType = "video/mp4";
        row.sizeBytes = 1L;
        row.partSizeBytes = 5L * 1024 * 1024;
        row.partCount = 1;
        row.objectKey = "original/1/" + uploadId;
        row.status = "FAILED";
        row.failureCode = "MEDIA_INVALID";
        row.attempts = 1;
        row.createdAt = Instant.now();
        row.updatedAt = row.createdAt;
        row.expiresAt = row.createdAt.plus(Duration.ofHours(24));
        row.cleanupDueAt = row.createdAt.minusSeconds(1);
        row.cleanupAttempts = 0;
        assertEquals(1, uploads.insert(row));

        String firstToken = UUID.randomUUID().toString();
        assertEquals(1, uploads.claimCleanup(uploadId,
                Instant.now().plus(Duration.ofMinutes(5)), firstToken));
        Instant nextRun = Instant.now().plus(Duration.ofMinutes(2));
        assertEquals(1, uploads.retryCleanup(uploadId, firstToken,
                nextRun, "OBJECT_STORAGE_UNAVAILABLE"));
        UploadRow waiting = uploads.byId(uploadId);
        assertEquals("FAILED", waiting.status);
        assertEquals("OBJECT_STORAGE_UNAVAILABLE", waiting.cleanupFailureCode);
        assertEquals(1, waiting.cleanupAttempts);
        assertNull(waiting.cleanupCompletedAt);
        assertEquals(0, uploads.finishCleanup(uploadId, firstToken));
        assertEquals(0, uploads.claimCleanup(uploadId,
                Instant.now().plus(Duration.ofMinutes(5)),
                UUID.randomUUID().toString()));

        jdbc.update("UPDATE video_uploads SET cleanup_due_at="
                + "UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE id=?", uploadId);
        session.clearCache();
        String secondToken = UUID.randomUUID().toString();
        assertEquals(1, uploads.claimCleanup(uploadId,
                Instant.now().plus(Duration.ofMinutes(5)), secondToken));
        assertEquals(0, uploads.finishCleanup(uploadId, firstToken));
        assertEquals(1, uploads.finishCleanup(uploadId, secondToken));
        assertNotNull(uploads.byId(uploadId).cleanupCompletedAt);
        assertEquals(2, uploads.byId(uploadId).cleanupAttempts);
    }
}
