package com.videocheak.media;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** Remove only the completed test upload named by the runner. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendUpload20mCleanupIT {
    @Autowired UploadMapper uploads;
    @Autowired MediaStorage storage;
    @Autowired JdbcTemplate jdbc;

    @Test
    void cleanupNamedReadyUpload() {
        String id = UUID.fromString(System.getenv("TEST_UPLOAD_ID")).toString();
        UploadRow row = uploads.byId(id);
        if (row == null) {
            return;
        }
        if ("CANCELLED".equals(row.status)) {
            assertFalse(storage.exists(row.objectKey));
            jdbc.update("DELETE FROM video_uploads WHERE id=?", id);
            return;
        }
        if (!"READY".equals(row.status)) {
            throw new IllegalStateException("Cleanup requires READY/CANCELLED: " + id);
        }
        storage.delete(row.objectKey);
        assertFalse(storage.exists(row.objectKey));
        jdbc.update("DELETE FROM media_events WHERE event_key=?", "VIDEO_READY:" + id);
        jdbc.update("DELETE FROM videos WHERE upload_id=?", id);
        jdbc.update("DELETE FROM video_uploads WHERE id=?", id);
    }
}
