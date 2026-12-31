package com.videocheak.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendSyntheticVideoCleanupIT {
    @Autowired VideoMapper videos;
    @Autowired ReviewTaskMapper tasks;
    @Autowired MediaStorage storage;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @Test
    void deleteOnlyFinishedSyntheticVideoFixture() throws Exception {
        Path reportFile = Path.of(System.getenv("TEST_LONG_OUTPUT"));
        JsonNode report = json.readTree(reportFile.toFile());
        assertEquals("PASS", report.path("status").asText());
        long videoId = report.path("videoId").asLong();
        long taskId = report.path("taskId").asLong();
        VideoRow video = videos.selectById(videoId);
        assertNotNull(video);
        assertTrue(video.objectKey.matches(
                "backend-perf/(long|short)/[0-9a-f-]{36}"));
        assertEquals(videoId, tasks.byId(taskId).videoId);

        Long caseId = scalar("SELECT id FROM human_review_cases WHERE task_id=?", taskId);
        if (caseId != null) {
            jdbc.update("DELETE FROM human_review_actions WHERE case_id=?", caseId);
            jdbc.update("DELETE FROM human_review_assignments WHERE case_id=?", caseId);
            jdbc.update("DELETE FROM human_review_cases WHERE id=?", caseId);
        }
        Long agentId = scalar("SELECT id FROM agent_reviews WHERE task_id=?", taskId);
        if (agentId != null) {
            for (String encoded : jdbc.queryForList("SELECT snapshot_keys_json "
                    + "FROM agent_rescans WHERE agent_review_id=?",
                    String.class, agentId)) {
                for (JsonNode key : json.readTree(encoded)) {
                    assertTrue(key.asText().startsWith("agent-rescan/"
                            + agentId + "/"));
                    storage.delete(key.asText());
                }
            }
            jdbc.update("DELETE FROM agent_rescans WHERE agent_review_id=?", agentId);
            jdbc.update("DELETE FROM agent_trace_events WHERE agent_review_id=?", agentId);
            jdbc.update("DELETE FROM agent_assessments WHERE agent_review_id=?", agentId);
            jdbc.update("DELETE FROM agent_reviews WHERE id=?", agentId);
        }
        Long analysisId = scalar("SELECT id FROM analysis_tasks WHERE task_id=?", taskId);
        if (analysisId != null) {
            for (String key : jdbc.queryForList("SELECT object_key FROM analysis_evidence "
                    + "WHERE analysis_task_id=? AND object_key IS NOT NULL",
                    String.class, analysisId)) {
                assertTrue(key.startsWith("evidence/" + analysisId + "/"));
                storage.delete(key);
            }
            jdbc.update("DELETE l FROM analysis_candidate_evidence l JOIN "
                    + "analysis_candidates c ON c.id=l.candidate_id "
                    + "WHERE c.analysis_task_id=?", analysisId);
            jdbc.update("DELETE FROM analysis_candidates WHERE analysis_task_id=?", analysisId);
            jdbc.update("DELETE FROM analysis_evidence WHERE analysis_task_id=?", analysisId);
            jdbc.update("DELETE FROM analysis_coverage WHERE analysis_task_id=?", analysisId);
            jdbc.update("DELETE FROM analysis_context WHERE analysis_task_id=?", analysisId);
            jdbc.update("DELETE FROM analysis_tasks WHERE id=?", analysisId);
        }
        storage.delete(video.objectKey);
        assertFalse(storage.exists(video.objectKey));
        jdbc.update("DELETE FROM review_task_actions WHERE task_id=?", taskId);
        jdbc.update("DELETE FROM review_task_stages WHERE task_id=?", taskId);
        jdbc.update("DELETE FROM media_events WHERE video_id=?", videoId);
        jdbc.update("DELETE FROM review_tasks WHERE id=?", taskId);
        jdbc.update("DELETE FROM videos WHERE id=?", videoId);
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM videos WHERE id=?", Integer.class, videoId));
        String label = video.objectKey.split("/")[1];
        Path result = reportFile.resolveSibling(label + "-cleanup.json");
        Files.writeString(result, json.writerWithDefaultPrettyPrinter()
                .writeValueAsString(Map.of("finishedAtUtc", Instant.now().toString(),
                        "videoId", videoId, "taskId", taskId,
                        "objectPresent", false, "remainingVideoRows", 0)));
    }

    private Long scalar(String sql, long id) {
        var values = jdbc.queryForList(sql, Long.class, id);
        return values.isEmpty() ? null : values.get(0);
    }
}
