package com.videocheak.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.agent.AgentReviewService;
import com.videocheak.analysis.AnalysisService;
import com.videocheak.media.MediaProbe;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** Synthetic video; real ffprobe/OCR/ASR, local mock Agent only. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendSyntheticVideoPerfIT {
    @Autowired VideoMapper videos;
    @Autowired MediaStorage storage;
    @Autowired MediaProbe probe;
    @Autowired ReviewTaskService service;
    @Autowired ReviewTaskMapper tasks;
    @Autowired AnalysisService analysis;
    @Autowired AgentReviewService agent;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @Test
    void realLocalInferenceOnSyntheticVideo() throws Exception {
        Path source = Path.of(System.getenv("TEST_LONG_VIDEO_PATH"));
        Path output = Path.of(System.getenv("TEST_LONG_OUTPUT"));
        String label = System.getenv().getOrDefault("TEST_PERF_LABEL", "long");
        assertTrue(label.matches("long|short"));
        long minimumDurationMs = Long.parseLong(System.getenv().getOrDefault(
                "TEST_MIN_DURATION_MS", "7100000"));
        long maximumDurationMs = Long.parseLong(System.getenv().getOrDefault(
                "TEST_MAX_DURATION_MS", "7200000"));
        int minimumCandidates = Integer.parseInt(System.getenv().getOrDefault(
                "TEST_MIN_CANDIDATES", "0"));
        assertTrue(Files.isRegularFile(source));
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("runId", "BACKEND_PERF_1");
        report.put("mode", System.getenv().getOrDefault("TEST_PERF_MODE",
                "synthetic video, real MinIO/ffprobe/local OCR/ASR;"
                        + " Agent endpoint localhost mock"));
        report.put("startedAtUtc", Instant.now().toString());
        report.put("sourceBytes", Files.size(source));
        report.put("sourceSha256", sha256(source));
        report.put("status", "RUNNING");
        write(output, report);

        String key = "backend-perf/" + label + "/" + UUID.randomUUID();
        long putBegin = System.nanoTime();
        storage.putEvidence(key, Files.readAllBytes(source), "video/mp4");
        report.put("putObjectMs", elapsed(putBegin));
        MediaProbe.Metadata metadata = probe.probe(storage.readUrl(key));
        assertTrue(metadata.durationMs() >= minimumDurationMs
                && metadata.durationMs() <= maximumDurationMs);
        report.put("durationMs", metadata.durationMs());
        report.put("audioTracks", metadata.audioTracksJson());
        VideoRow video = new VideoRow();
        video.ownerId = 1L;
        video.uploadId = UUID.randomUUID().toString();
        video.fileName = source.getFileName().toString();
        video.objectKey = key;
        video.sizeBytes = Files.size(source);
        video.durationMs = metadata.durationMs();
        video.formatName = metadata.format();
        video.videoCodec = metadata.videoCodec();
        video.audioTracks = metadata.audioTracksJson();
        video.version = 0;
        video.status = "PENDING_REVIEW";
        video.createdAt = Instant.now();
        assertEquals(1, videos.insert(video));
        service.onVideoReady(video.id);
        ReviewTaskRow task = tasks.byVideo(video.id);
        assertNotNull(task);
        report.put("videoId", video.id);
        report.put("taskId", task.id);
        write(output, report);

        long totalBegin = System.nanoTime();
        String mediaToken = service.claim(task.id, 0, 0);
        assertNotNull(mediaToken);
        long mediaBegin = System.nanoTime();
        service.checkMedia(task.id, mediaToken);
        service.succeed(task.id, mediaToken);
        report.put("mediaCheckMs", elapsed(mediaBegin));
        assertEquals("AD_EVIDENCE", tasks.byId(task.id).currentStage);
        report.put("stage", "AD_EVIDENCE");
        write(output, report);

        String analysisToken = service.claim(task.id, 1, 0);
        assertNotNull(analysisToken);
        var heartbeat = Executors.newSingleThreadScheduledExecutor();
        heartbeat.scheduleAtFixedRate(
                () -> service.renew(task.id, analysisToken), 60, 60,
                TimeUnit.SECONDS);
        AtomicLong peakHeap = new AtomicLong();
        var sampler = Executors.newSingleThreadScheduledExecutor();
        sampler.scheduleAtFixedRate(() -> peakHeap.accumulateAndGet(
                ManagementFactory.getMemoryMXBean().getHeapMemoryUsage()
                        .getUsed(), Math::max), 0, 1, TimeUnit.SECONDS);
        long analysisBegin = System.nanoTime();
        try {
            analysis.run(task.id, analysisToken);
        } finally {
            heartbeat.shutdownNow();
            sampler.shutdownNow();
        }
        report.put("analysisMs", elapsed(analysisBegin));
        report.put("peakJavaHeapBytesDuringAnalysis", peakHeap.get());
        service.succeed(task.id, analysisToken);
        var state = jdbc.queryForMap("SELECT id,status,candidate_count,"
                + "coverage_status FROM analysis_tasks WHERE task_id=?", task.id);
        report.put("analysis", state);
        assertTrue(((Number) state.get("candidate_count")).intValue()
                >= minimumCandidates);
        report.put("coverage", jdbc.queryForMap("""
                SELECT COUNT(*) AS segments,
                  SUM(visual_status='COMPLETE') AS visualComplete,
                  SUM(audio_status='NOT_APPLICABLE') AS noAudio,
                  SUM(failure_code IS NOT NULL) AS failures
                FROM analysis_coverage WHERE analysis_task_id=?
                """, state.get("id")));
        report.put("stage", "AGENT_REVIEW");
        write(output, report);

        String agentToken = service.claim(task.id, 2, 0);
        assertNotNull(agentToken);
        long agentBegin = System.nanoTime();
        agent.run(task.id, agentToken);
        service.succeed(task.id, agentToken);
        report.put("agentMs", elapsed(agentBegin));
        report.put("taskTotalMs", elapsed(totalBegin));
        report.put("finalTaskStatus", tasks.byId(task.id).status);
        report.put("agent", jdbc.queryForMap("SELECT status,recommendation,"
                + "assessment_count,coverage_status FROM agent_reviews "
                + "WHERE task_id=?", task.id));
        report.put("finishedAtUtc", Instant.now().toString());
        report.put("status", "PASS");
        write(output, report);
        assertEquals("SUCCEEDED", tasks.byId(task.id).status);
        assertEquals("COMPLETE", state.get("coverage_status"));
    }

    private static long elapsed(long begin) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
    }

    private static String sha256(Path file) throws Exception {
        byte[] data = java.security.MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(file));
        return java.util.HexFormat.of().formatHex(data);
    }

    private void write(Path target, Map<String, Object> report) throws Exception {
        Files.createDirectories(target.getParent());
        json.writerWithDefaultPrettyPrinter().writeValue(target.toFile(), report);
    }
}
