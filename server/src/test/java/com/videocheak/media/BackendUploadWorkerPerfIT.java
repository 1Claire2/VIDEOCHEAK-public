package com.videocheak.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** Complete only upload IDs supplied by the controlled HTTP benchmark. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendUploadWorkerPerfIT {
    @Autowired MediaWorker worker;
    @Autowired UploadMapper uploads;
    @Autowired MediaStorage storage;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @Test
    void measureMergeAndProbeForIndependentUploads() throws Exception {
        Path manifest = Path.of(System.getenv("TEST_UPLOAD_MANIFEST"));
        JsonNode ids = json.readTree(manifest.toFile()).get("uploadIds");
        assertEquals(3, ids.size());
        List<Map<String, Object>> raw = new ArrayList<>();
        for (JsonNode node : ids) {
            String uploadId = UUID.fromString(node.asText()).toString();
            UploadRow pending = uploads.byId(uploadId);
            assertNotNull(pending);
            assertEquals("COMPLETING", pending.status);
            String key = pending.objectKey;
            long mergeBegin = System.nanoTime();
            worker.processUpload(uploadId);
            long mergeMs = (System.nanoTime() - mergeBegin) / 1_000_000;
            assertEquals("VERIFYING", uploads.byId(uploadId).status);
            long probeBegin = System.nanoTime();
            worker.processUpload(uploadId);
            long probeMs = (System.nanoTime() - probeBegin) / 1_000_000;
            UploadRow ready = uploads.byId(uploadId);
            assertEquals("READY", ready.status);
            assertNotNull(ready.videoId);
            assertTrue(storage.exists(key));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM videos "
                    + "WHERE upload_id=?", Integer.class, uploadId));
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM media_events "
                    + "WHERE event_key=?", Integer.class,
                    "VIDEO_READY:" + uploadId));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("uploadId", uploadId);
            item.put("bytes", ready.sizeBytes);
            item.put("partCount", ready.partCount);
            item.put("mergeMs", mergeMs);
            item.put("probeMs", probeMs);
            item.put("totalWorkerMs", mergeMs + probeMs);
            item.put("finalStatus", ready.status);
            item.put("objectPresentBeforeCleanup", true);
            raw.add(item);
        }
        Path output = Path.of(System.getenv("TEST_UPLOAD_WORKER_OUTPUT"));
        Files.createDirectories(output.getParent());
        json.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), Map.of(
                "runId", "BACKEND_PERF_1", "finishedAtUtc", Instant.now().toString(),
                "mode", "real MinIO merge and ffprobe; targeted worker calls",
                "uploads", raw));

        for (JsonNode node : ids) {
            String uploadId = node.asText();
            UploadRow ready = uploads.byId(uploadId);
            storage.delete(ready.objectKey);
            assertTrue(!storage.exists(ready.objectKey));
            jdbc.update("DELETE FROM media_events WHERE event_key=?",
                    "VIDEO_READY:" + uploadId);
            jdbc.update("DELETE FROM videos WHERE upload_id=?", uploadId);
            jdbc.update("DELETE FROM video_uploads WHERE id=?", uploadId);
        }
    }
}
