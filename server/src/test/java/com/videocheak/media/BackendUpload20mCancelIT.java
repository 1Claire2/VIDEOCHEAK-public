package com.videocheak.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** Abort only the named partial upload and assert its terminal state. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendUpload20mCancelIT {
    @Autowired MediaWorker worker;
    @Autowired UploadMapper uploads;
    @Autowired MediaStorage storage;
    @Autowired JdbcTemplate jdbc;

    @Test
    void cancelOnlyNamedUpload() {
        String id = UUID.fromString(System.getenv("TEST_UPLOAD_ID")).toString();
        assertEquals("CANCELLING", uploads.byId(id).status);
        worker.processUpload(id);
        UploadRow row = uploads.byId(id);
        assertEquals("CANCELLED", row.status);
        assertFalse(storage.exists(row.objectKey));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM videos WHERE upload_id=?", Integer.class, id));
    }
}
