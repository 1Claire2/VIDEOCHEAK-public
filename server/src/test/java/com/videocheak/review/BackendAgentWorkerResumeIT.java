package com.videocheak.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.videocheak.ServerApplication;
import com.videocheak.agent.AgentReviewService;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "app.scheduling.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "app.agent.model-name=worker-resume-fake",
        "app.agent.api-key=local-fixture-only"
})
@EnabledIfEnvironmentVariable(named = "VC_AGENT_WORKER_RESUME_IT", matches = "1")
@Timeout(150)
class BackendAgentWorkerResumeIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MODEL = "worker-resume-fake";
    private static final String STALE_RESULT = "TEST_AGENT_STALE";
    private static final String LISTENER_STOPPED = "TEST_AGENT_LISTENER_STOPPED";
    private static final String READY = "TEST_AGENT_WORKER_READY";
    private static HttpServer model;
    private static ExecutorService modelThreads;
    private static volatile ModelRun currentRun;

    @Autowired VideoMapper videos;
    @Autowired ReviewTaskMapper tasks;
    @Autowired ReviewStageMapper stages;
    @Autowired ReviewEventMapper events;
    @Autowired ReviewOutboxPublisher publisher;
    @Autowired ReviewRecovery recovery;
    @Autowired RabbitListenerEndpointRegistry listeners;
    @Autowired JdbcTemplate jdbc;
    @TempDir Path directory;

    @DynamicPropertySource
    static void localModel(DynamicPropertyRegistry properties) throws IOException {
        model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        modelThreads = Executors.newVirtualThreadPerTaskExecutor();
        model.setExecutor(modelThreads);
        model.createContext("/v1/chat/completions", BackendAgentWorkerResumeIT::respondToModel);
        model.start();
        properties.add("app.agent.model-url", BackendAgentWorkerResumeIT::modelUrl);
    }

    @AfterAll
    static void stopModel() {
        if (model != null) {
            model.stop(0);
            modelThreads.shutdownNow();
        }
    }

    @Test
    void killedWorkerResumesAtFirstUncommittedCandidateOverRabbitMq() throws Exception {
        verifyRecovery(true);
    }

    @Test
    void lateWorkerCannotOverwriteCheckpointOrFinalReport() throws Exception {
        verifyRecovery(false);
    }

    private void verifyRecovery(boolean kill) throws Exception {
        Fixture fixture = seedCompletedEvidence();
        ModelRun run = new ModelRun(fixture.candidates().get(2));
        currentRun = run;
        Path log = directory.resolve("old-worker.log");
        Process child = startWorker(log);
        try (PrintWriter commands = new PrintWriter(child.getOutputStream(), true)) {
            awaitChild(child, log, READY);
            assertEquals(1, events.add("TASK_RUN:" + fixture.taskId() + ":0:0",
                    "TASK_RUN", fixture.videoId(), fixture.taskId(), 0, 0));
            publisher.publishDue();
            assertTrue(run.thirdStarted.await(25, TimeUnit.SECONDS),
                    () -> "Worker did not enter the third model call. " + childLog(log));
            ReviewTaskRow first = tasks.byId(fixture.taskId());
            assertEquals("RUNNING", first.status);
            assertEquals(1, first.attempts);
            assertNotNull(first.executionToken);
            List<Map<String, Object>> checkpoints = assessments(fixture.taskId());
            assertEquals(fixture.candidates().subList(0, 2), candidateIds(checkpoints));
            assertEquals(2, report(fixture.taskId()).get("assessment_count"));
            assertEquals(fixture.candidates().subList(0, 3), run.calls());

            if (kill) {
                child.destroyForcibly();
                assertTrue(child.waitFor(10, TimeUnit.SECONDS));
                assertFalse(child.isAlive());
                run.release.countDown();
            } else {
                // Stop intake so the old process cannot consume the retry. Keep its model call alive.
                commands.println("stop-listener");
                awaitChild(child, log, LISTENER_STOPPED);
                assertTrue(child.isAlive());
            }

            // Advance fixture timestamps only. The regular recovery and outbox code perform all transitions.
            assertEquals(1, jdbc.update("""
                    UPDATE review_tasks SET lease_until=UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                    WHERE id=? AND execution_token=?
                    """, fixture.taskId(), first.executionToken));
            recovery.recover();
            ReviewTaskRow waiting = tasks.byId(fixture.taskId());
            assertEquals("RETRY_WAIT", waiting.status);
            assertEquals("WORKER_TIMEOUT", waiting.failureCode);
            assertEquals("AGENT_REVIEW", waiting.currentStage);
            assertEquals(1, jdbc.update("""
                    UPDATE review_tasks SET next_run_at=UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                    WHERE id=? AND status='RETRY_WAIT'
                    """, fixture.taskId()));
            recovery.recover();
            assertEquals("QUEUED", tasks.byId(fixture.taskId()).status);

            listeners.start();
            publisher.publishDue();
            await("retry to finish", () -> List.of("SUCCEEDED", "FAILED", "RETRY_WAIT")
                    .contains(tasks.byId(fixture.taskId()).status));
            ReviewTaskRow complete = tasks.byId(fixture.taskId());
            assertEquals("SUCCEEDED", complete.status, () -> String.valueOf(complete.failureCode));
            assertEquals(2, complete.attempts);
            assertEquals("AGENT_REVIEW", complete.currentStage);

            List<Long> expectedCalls = new ArrayList<>(fixture.candidates().subList(0, 3));
            expectedCalls.addAll(fixture.candidates().subList(2, 5));
            assertEquals(expectedCalls, run.calls());
            List<Map<String, Object>> completedAssessments = assessments(fixture.taskId());
            assertEquals(fixture.candidates(), candidateIds(completedAssessments));
            assertEquals(checkpoints, completedAssessments.subList(0, 2));
            assertEquals("retry-result", completedAssessments.get(2).get("reason"));
            Map<String, Object> completedReport = report(fixture.taskId());
            assertEquals("COMPLETED", completedReport.get("status"));
            assertEquals("REVIEW_REQUIRED", completedReport.get("recommendation"));
            assertEquals(5, completedReport.get("assessment_count"));
            assertEquals(2, completedReport.get("execution_attempt"));
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agent_reviews WHERE task_id=?", Integer.class, fixture.taskId()));
            assertEquals(2, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM media_events
                    WHERE task_id=? AND event_type='TASK_RUN' AND status='SENT'
                    """, Integer.class, fixture.taskId()));

            if (!kill) {
                run.release.countDown();
                awaitChild(child, log, STALE_RESULT);
                assertEquals(completedAssessments, assessments(fixture.taskId()));
                assertEquals(completedReport, report(fixture.taskId()));
                ReviewTaskRow afterLateResponse = tasks.byId(fixture.taskId());
                assertEquals("SUCCEEDED", afterLateResponse.status);
                assertEquals(2, afterLateResponse.attempts);
                assertEquals(complete.version, afterLateResponse.version);
                assertEquals(expectedCalls, run.calls());
            }
            System.out.printf("Agent recovery passed: %s, calls by candidate=[1,1,2,1,1], assessments=5, attempts=2%n",
                    kill ? "forced process kill" : "stale model response rejected");
        } finally {
            listeners.stop();
            try {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    assertTrue(child.waitFor(10, TimeUnit.SECONDS));
                }
            } finally {
                run.release.countDown();
            }
        }
    }

    private Fixture seedCompletedEvidence() {
        VideoRow video = new VideoRow();
        video.ownerId = 1L;
        video.uploadId = UUID.randomUUID().toString();
        video.fileName = "agent-worker-resume.mp4";
        video.objectKey = "fixture/" + video.uploadId;
        video.sizeBytes = 1L;
        video.durationMs = 20_000L;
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
        stages.add(task.id);
        stages.addEvidence(task.id);
        stages.addAgent(task.id);
        stages.finish(task.id, "MEDIA_CHECK", "SUCCEEDED", null);
        stages.finish(task.id, "AD_EVIDENCE", "SUCCEEDED", null);

        jdbc.update("""
                INSERT INTO analysis_tasks(task_id,video_id,video_version,generation,execution_attempt,
                    analysis_version,status,candidate_count,coverage_status,context_status,created_at)
                VALUES(?,?,0,0,1,'v1','COMPLETED',5,'COMPLETE','COMPLETE',UTC_TIMESTAMP(3))
                """, task.id, video.id);
        Long analysisId = jdbc.queryForObject(
                "SELECT id FROM analysis_tasks WHERE task_id=?", Long.class, task.id);
        jdbc.update("""
                INSERT INTO analysis_coverage(analysis_task_id,start_ms,end_ms,visual_status,audio_status,code_status)
                VALUES(?,0,20000,'COMPLETE','COMPLETE','COMPLETE')
                """, analysisId);

        for (int index = 1; index <= 5; index++) {
            int start = index * 1000;
            jdbc.update("""
                    INSERT INTO analysis_candidates(analysis_task_id,types,start_ms,end_ms,
                        occurrences,context_start_ms,context_end_ms)
                    VALUES(?,'CONTACT',?,?,1,?,?)
                    """, analysisId, start, start + 500, start, start + 500);
            jdbc.update("""
                    INSERT INTO analysis_evidence(analysis_task_id,source,start_ms,end_ms,raw_text,model_version)
                    VALUES(?,'ASR',?,?,?,'fixture')
                    """, analysisId, start, start + 500, "Candidate " + index);
            jdbc.update("""
                    INSERT INTO analysis_candidate_evidence(candidate_id,evidence_id)
                    SELECT c.id,e.id FROM analysis_candidates c
                    JOIN analysis_evidence e ON e.analysis_task_id=c.analysis_task_id AND e.start_ms=c.start_ms
                    WHERE c.analysis_task_id=? AND c.start_ms=?
                    """, analysisId, start);
        }
        return new Fixture(task.id, video.id, jdbc.queryForList("""
                SELECT id FROM analysis_candidates WHERE analysis_task_id=? ORDER BY start_ms,id
                """, Long.class, analysisId));
    }

    private Map<String, Object> report(long taskId) {
        return jdbc.queryForMap("SELECT * FROM agent_reviews WHERE task_id=?", taskId);
    }

    private List<Map<String, Object>> assessments(long taskId) {
        return jdbc.queryForList("""
                SELECT a.* FROM agent_assessments a JOIN agent_reviews r ON r.id=a.agent_review_id
                WHERE r.task_id=? ORDER BY a.start_ms,a.id
                """, taskId);
    }

    private static List<Long> candidateIds(List<Map<String, Object>> rows) {
        return rows.stream().map(row -> ((Number) row.get("candidate_id")).longValue()).toList();
    }

    private static Process startWorker(Path log) throws IOException {
        String java = ProcessHandle.current().info().command().orElseThrow();
        return new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                ChildWorker.class.getName(), modelUrl())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    private static void awaitChild(Process child, Path log, String marker) throws Exception {
        await(marker, () -> childLog(log).contains(marker) || !child.isAlive());
        assertTrue(childLog(log).contains(marker), () -> "Missing " + marker + ": " + childLog(log));
    }

    private static String childLog(Path log) {
        try {
            return Files.readString(log);
        } catch (IOException unreadable) {
            return "";
        }
    }

    private static void await(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(35).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertTrue(condition.getAsBoolean(), () -> "Timed out: " + description);
    }

    private static String modelUrl() {
        return "http://127.0.0.1:" + model.getAddress().getPort() + "/v1/chat/completions";
    }

    private static void respondToModel(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode messages = JSON.readTree(exchange.getRequestBody()).path("messages");
            JsonNode candidate = JSON.readTree(messages.get(messages.size() - 1)
                    .path("content").get(0).path("text").asText()).path("candidate");
            long id = candidate.path("candidateId").asLong();
            ModelRun run = currentRun;
            run.calls.add(id);
            String reason = "checkpoint-result";
            if (id == run.third && run.thirdStarted.getCount() != 0) {
                run.thirdStarted.countDown();
                try {
                    if (!run.release.await(80, TimeUnit.SECONDS)) {
                        exchange.sendResponseHeaders(504, -1);
                        return;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                reason = "late-original-result";
            } else if (id == run.third) {
                reason = "retry-result";
            }
            String content = JSON.writeValueAsString(Map.of(
                    "recommendation", "REVIEW_REQUIRED", "reason", reason,
                    "ruleIds", List.of(), "counterEvidenceIds", List.of(),
                    "evidenceIds", List.of(candidate.path("evidenceIds").get(0).asText()),
                    "unresolvedQuestions", List.of()));
            byte[] body = JSON.writeValueAsBytes(Map.of("choices", List.of(Map.of(
                    "finish_reason", "stop", "message", Map.of("content", content)))));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private record Fixture(long taskId, long videoId, List<Long> candidates) {}

    private static final class ModelRun {
        final long third;
        final CountDownLatch thirdStarted = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final List<Long> calls = new CopyOnWriteArrayList<>();

        ModelRun(long third) {
            this.third = third;
        }

        List<Long> calls() {
            return List.copyOf(calls);
        }
    }

    /** Real RabbitMQ listener in a separate JVM, with an observation point for the late exit. */
    public static final class ChildWorker {
        public static void main(String[] args) {
            SpringApplication app = new SpringApplication(ServerApplication.class);
            app.addInitializers(context -> context.getBeanFactory().addBeanPostProcessor(
                    new BeanPostProcessor() {
                        @Override
                        public Object postProcessAfterInitialization(Object bean, String name) {
                            if (!(bean instanceof AgentReviewService)) return bean;
                            ProxyFactory proxy = new ProxyFactory(bean);
                            proxy.setProxyTargetClass(true);
                            proxy.addAdvice((MethodInterceptor) invocation -> {
                                try {
                                    return invocation.proceed();
                                } catch (AgentReviewService.StaleAgentException stale) {
                                    if ("run".equals(invocation.getMethod().getName())) {
                                        System.out.println(STALE_RESULT);
                                    }
                                    throw stale;
                                }
                            });
                            return proxy.getProxy();
                        }
                    }));
            try (var context = app.run("--server.port=0", "--server.address=127.0.0.1",
                    "--app.scheduling.enabled=false",
                    "--spring.rabbitmq.listener.simple.auto-startup=true",
                    "--app.agent.model-url=" + args[0],
                    "--app.agent.model-name=" + MODEL,
                    "--app.agent.api-key=local-fixture-only");
                 Scanner commands = new Scanner(System.in)) {
                System.out.println(READY);
                while (commands.hasNextLine()) {
                    if ("stop-listener".equals(commands.nextLine())) {
                        context.getBean(RabbitListenerEndpointRegistry.class).stop();
                        System.out.println(LISTENER_STOPPED);
                    }
                }
            }
        }
    }
}
