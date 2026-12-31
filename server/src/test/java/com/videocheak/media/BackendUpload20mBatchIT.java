package com.videocheak.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** Processes or cleans only upload IDs supplied by a local batch manifest. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendUpload20mBatchIT {
    @Autowired MediaWorker worker;
    @Autowired UploadMapper uploads;
    @Autowired MediaStorage storage;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @Test
    void runNamedBatch() throws Exception {
        Path manifest = Path.of(System.getenv("TEST_BATCH_MANIFEST"));
        JsonNode nodes = json.readTree(manifest.toFile()).get("uploadIds");
        assertTrue(nodes.size() > 0);
        List<Map<String, Object>> results = new ArrayList<>();
        String action = System.getenv("TEST_BATCH_ACTION");
        for (JsonNode node : nodes) {
            String id = UUID.fromString(node.asText()).toString();
            UploadRow row = uploads.byId(id);
            assertNotNull(row);
            if ("cleanup".equals(action)) {
                if ("READY".equals(row.status)) {
                    storage.delete(row.objectKey);
                    assertFalse(storage.exists(row.objectKey));
                    jdbc.update("DELETE FROM media_events WHERE event_key=?",
                            "VIDEO_READY:" + id);
                    jdbc.update("DELETE FROM videos WHERE upload_id=?", id);
                } else {
                    assertEquals("CANCELLED", row.status);
                    assertFalse(storage.exists(row.objectKey));
                }
                jdbc.update("DELETE FROM video_uploads WHERE id=?", id);
                continue;
            }
            assertEquals("process", action);
            if ("CANCELLING".equals(row.status)) {
                worker.processUpload(id);
                assertEquals("CANCELLED", uploads.byId(id).status);
                assertFalse(storage.exists(row.objectKey));
                assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM videos "
                        + "WHERE upload_id=?", Integer.class, id));
                results.add(Map.of("uploadId", id, "status", "CANCELLED"));
                continue;
            }
            assertEquals("COMPLETING", row.status);
            long beginMerge = System.nanoTime();
            worker.processUpload(id);
            long mergeMs = (System.nanoTime() - beginMerge) / 1_000_000;
            assertEquals("VERIFYING", uploads.byId(id).status);
            long beginProbe = System.nanoTime();
            worker.processUpload(id);
            long probeMs = (System.nanoTime() - beginProbe) / 1_000_000;
            UploadRow ready = uploads.byId(id);
            assertEquals("READY", ready.status);
            assertTrue(storage.exists(ready.objectKey));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM videos "
                    + "WHERE upload_id=?", Integer.class, id));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM media_events "
                    + "WHERE event_key=?", Integer.class, "VIDEO_READY:" + id));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("uploadId", id);
            result.put("mergeMs", mergeMs);
            result.put("probeMs", probeMs);
            result.put("videoId", ready.videoId);
            result.put("status", "READY");
            results.add(result);
        }
        if (!"cleanup".equals(action)) {
            Path output = Path.of(System.getenv("TEST_BATCH_OUTPUT"));
            Files.createDirectories(output.getParent());
            json.writerWithDefaultPrettyPrinter().writeValue(output.toFile(),
                    Map.of("uploads", results));
        }
    }
}
