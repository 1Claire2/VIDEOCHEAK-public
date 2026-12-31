package com.videocheak.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import com.videocheak.agent.AgentReviewService;
import com.videocheak.analysis.AnalysisService;
import com.videocheak.human.HumanReviewService;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/** Opt-in controlled benchmark; no remote model or shared RabbitMQ queue. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendControlledQueuePerfIT {
    private static final int DELAY_MS = 200;
    @Autowired VideoMapper videos;
    @Autowired ReviewTaskMapper tasks;
    @Autowired ReviewStageMapper stages;
    @Autowired ReviewTaskService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Value("${spring.rabbitmq.host}") String rabbitHost;
    @Value("${spring.rabbitmq.port}") int rabbitPort;
    @Value("${spring.rabbitmq.username}") String rabbitUser;
    @Value("${spring.rabbitmq.password}") String rabbitPassword;

    @Test
    void measureExclusiveQueueAtFixedDelay() throws Exception {
        String output = System.getenv("TEST_PERF_OUTPUT");
        if (output == null || output.isBlank()) {
            throw new IllegalStateException("TEST_PERF_OUTPUT required");
        }
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(rabbitHost);
        factory.setPort(rabbitPort);
        factory.setUsername(rabbitUser);
        factory.setPassword(rabbitPassword);
        List<Map<String, Object>> groups = new ArrayList<>();
        try (Connection connection = factory.newConnection()) {
            groups.add(runGroup(connection, 1, 4, true, 0));
            for (int concurrency : new int[] {1, 2, 4, 8}) {
                groups.add(runGroup(connection, concurrency, 20, false, 0));
            }
            groups.add(runGroup(connection, 4, 20, false, 1000));
        }
        Path target = Path.of(output);
        Files.createDirectories(target.getParent());
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("mode", "exclusive RabbitMQ queue + real MySQL task transitions"
                + " + fixed-delay mocked Agent");
        report.put("delayMs", DELAY_MS);
        report.put("createdAtUtc", Instant.now().toString());
        report.put("groups", groups);
        json.writerWithDefaultPrettyPrinter().writeValue(target.toFile(), report);
    }

    private Map<String, Object> runGroup(Connection connection, int concurrency,
            int count, boolean warmup, int backlogPauseMs) throws Exception {
        List<Fixture> fixtures = new ArrayList<>();
        AgentReviewService agent = mock(AgentReviewService.class);
        doAnswer(call -> {
            Thread.sleep(DELAY_MS);
            return null;
        }).when(agent).run(anyLong(), anyString());
        ReviewConsumer consumer = new ReviewConsumer(service,
                mock(AnalysisService.class), agent,
                mock(HumanReviewService.class), json, concurrency);
        Map<String, Object> result = new LinkedHashMap<>();
        try (Channel channel = connection.createChannel()) {
            String queue = channel.queueDeclare("", false, true, true, null).getQueue();
            for (int i = 0; i < count; i++) {
                fixtures.add(fixture());
            }
            long beginNs = System.nanoTime();
            Instant began = Instant.now();
            long cpuBefore = cpuNanos();
            long gcBefore = gcCount();
            for (Fixture fixture : fixtures) {
                ReviewMessage body = new ReviewMessage(0, "TASK_RUN",
                        fixture.taskId, fixture.videoId, 0,
                        "AGENT_REVIEW", 0, 0);
                channel.basicPublish("", queue, null,
                        json.writeValueAsBytes(body));
            }
            long peakReady = channel.messageCount(queue);
            if (backlogPauseMs > 0) Thread.sleep(backlogPauseMs);
            long readyBeforeDrain = channel.messageCount(queue);
            long drainBeginNs = System.nanoTime();
            for (int i = 0; i < count; i++) {
                GetResponse delivery = channel.basicGet(queue, false);
                assertTrue(delivery != null, "exclusive queue lost a message");
                var properties = new org.springframework.amqp.core.MessageProperties();
                properties.setDeliveryTag(delivery.getEnvelope().getDeliveryTag());
                consumer.receive(new org.springframework.amqp.core.Message(
                        delivery.getBody(), properties), channel);
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            while (System.nanoTime() < deadline) {
                int done = 0;
                for (Fixture fixture : fixtures) {
                    if ("SUCCEEDED".equals(tasks.byId(fixture.taskId).status)) done++;
                }
                if (done == count) break;
                Thread.sleep(20);
            }
            for (Fixture fixture : fixtures) {
                assertEquals("SUCCEEDED", tasks.byId(fixture.taskId).status);
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - beginNs);
            long drainElapsedMs = TimeUnit.NANOSECONDS.toMillis(
                    System.nanoTime() - drainBeginNs);
            List<Map<String, Object>> raw = new ArrayList<>();
            for (Fixture fixture : fixtures) {
                raw.add(jdbc.queryForMap("""
                    SELECT t.id AS taskId,t.status AS status,t.attempts AS attempts,
                      TIMESTAMPDIFF(MICROSECOND,t.created_at,s.started_at)/1000.0
                        AS queueWaitMs,
                      TIMESTAMPDIFF(MICROSECOND,s.started_at,s.finished_at)/1000.0
                        AS processMs,
                      TIMESTAMPDIFF(MICROSECOND,t.created_at,s.finished_at)/1000.0
                        AS totalMs
                    FROM review_tasks t JOIN review_task_stages s ON s.task_id=t.id
                    WHERE t.id=? AND s.name='AGENT_REVIEW'
                    """, fixture.taskId));
            }
            result.put("warmup", warmup);
            result.put("concurrency", concurrency);
            result.put("count", count);
            result.put("backlogPauseMs", backlogPauseMs);
            result.put("startedAtUtc", began.toString());
            result.put("finishedAtUtc", Instant.now().toString());
            result.put("elapsedMs", elapsedMs);
            result.put("throughputPerSecond", count * 1000.0 / elapsedMs);
            result.put("drainElapsedMs", drainElapsedMs);
            result.put("drainThroughputPerSecond",
                    count * 1000.0 / drainElapsedMs);
            result.put("peakRabbitReady", peakReady);
            result.put("readyBeforeDrain", readyBeforeDrain);
            result.put("finalRabbitReady", channel.messageCount(queue));
            result.put("processCpuMs", (cpuNanos() - cpuBefore) / 1_000_000);
            result.put("gcCountDelta", gcCount() - gcBefore);
            result.put("heapUsedBytesEnd", ManagementFactory.getMemoryMXBean()
                    .getHeapMemoryUsage().getUsed());
            result.put("tasks", raw);
        } finally {
            consumer.close();
            for (Fixture fixture : fixtures) cleanup(fixture);
        }
        return result;
    }

    private Fixture fixture() {
        VideoRow video = new VideoRow();
        video.ownerId = 1L;
        video.uploadId = UUID.randomUUID().toString();
        video.fileName = "backend-perf-fixture.mp4";
        video.objectKey = "backend-perf/" + video.uploadId;
        video.sizeBytes = 1L;
        video.durationMs = 1000L;
        video.formatName = "mp4";
        video.videoCodec = "mpeg4";
        video.audioTracks = "[]";
        video.version = 0;
        video.status = "PENDING_REVIEW";
        video.createdAt = Instant.now();
        assertEquals(1, videos.insert(video));

        ReviewTaskRow task = new ReviewTaskRow();
        task.videoId = video.id;
        task.videoVersion = 0;
        task.reviewRound = 1;
        task.ruleVersion = "v1";
        task.status = "QUEUED";
        task.currentStage = "AGENT_REVIEW";
        task.attempts = 0;
        task.maxAttempts = 3;
        task.generation = 0;
        task.version = 0;
        task.createdAt = Instant.now();
        task.updatedAt = task.createdAt;
        assertEquals(1, tasks.insert(task));
        stages.addAgent(task.id);
        return new Fixture(video.id, task.id);
    }

    private void cleanup(Fixture fixture) {
        jdbc.update("DELETE FROM media_events WHERE video_id=?", fixture.videoId);
        jdbc.update("DELETE FROM review_task_actions WHERE task_id=?", fixture.taskId);
        jdbc.update("DELETE FROM review_task_stages WHERE task_id=?", fixture.taskId);
        jdbc.update("DELETE FROM review_tasks WHERE id=?", fixture.taskId);
        jdbc.update("DELETE FROM videos WHERE id=?", fixture.videoId);
    }

    private static long cpuNanos() {
        var operating = (com.sun.management.OperatingSystemMXBean)
                ManagementFactory.getOperatingSystemMXBean();
        return operating.getProcessCpuTime();
    }

    private static long gcCount() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(item -> Math.max(0, item.getCollectionCount())).sum();
    }

    private record Fixture(long videoId, long taskId) { }
}
