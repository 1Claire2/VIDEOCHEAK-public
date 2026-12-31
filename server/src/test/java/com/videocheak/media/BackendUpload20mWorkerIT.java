package com.videocheak.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** Process only the upload ID supplied by the local 20-minute upload runner. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendUpload20mWorkerIT {
    @Autowired MediaWorker worker;
    @Autowired UploadMapper uploads;
    @Autowired MediaStorage storage;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @Test
    void processOnlyNamedUpload() throws Exception {
        String id = UUID.fromString(System.getenv("TEST_UPLOAD_ID")).toString();
        Path output = Path.of(System.getenv("TEST_UPLOAD_OUTPUT"));
        UploadRow pending = uploads.byId(id);
        assertNotNull(pending);
        assertEquals("COMPLETING", pending.status);

        long beginMerge = System.nanoTime();
        worker.processUpload(id);
        long mergeMs = (System.nanoTime() - beginMerge) / 1_000_000;
        assertEquals("VERIFYING", uploads.byId(id).status);

        long beginProbe = System.nanoTime();
        worker.processUpload(id);
        long probeMs = (System.nanoTime() - beginProbe) / 1_000_000;
        UploadRow ready = uploads.byId(id);
        assertEquals("READY", ready.status);
        assertNotNull(ready.videoId);
        assertTrue(storage.exists(ready.objectKey));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM videos WHERE upload_id=?", Integer.class, id));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM media_events WHERE event_key=?",
                Integer.class, "VIDEO_READY:" + id));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("uploadId", id);
        result.put("finishedAtUtc", Instant.now().toString());
        result.put("mergeMs", mergeMs);
        result.put("probeMs", probeMs);
        result.put("status", ready.status);
        result.put("videoId", ready.videoId);
        result.put("objectKey", ready.objectKey);
        Files.createDirectories(output.getParent());
        json.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), result);
    }
}
