package com.videocheak.human;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "server.servlet.session.cookie.secure=false",
            "app.scheduling.enabled=true",
            "spring.rabbitmq.listener.simple.auto-startup=true",
            "app.agent.model-name=publication-e2e-fake",
            "app.agent.api-key=local-fixture-only"
        })
@EnabledIfEnvironmentVariable(named = "VC_PUBLICATION_E2E", matches = "1")
class BackendPublicationE2EIT {
    private static final List<String> CATEGORIES = List.of(
            "SEXUAL_CONTENT", "VIOLENCE_POLITICS", "AD_DIVERSION", "BAD_VISUAL");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger MODEL_CALLS = new AtomicInteger();
    private static HttpServer fixture;

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @TempDir Path directory;

    @DynamicPropertySource
    static void localInferenceAndModel(DynamicPropertyRegistry properties) throws IOException {
        fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/ocr", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                respond(exchange, Map.of("lines", List.of(Map.of(
                        "text", "微信号 abc123 加V领取福利",
                        "confidence", 0.99, "box", List.of(0.1, 0.1, 0.8, 0.2)))));
            }
        });
        fixture.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                JsonNode messages = request.path("messages");
                JsonNode candidate = JSON.readTree(messages.get(messages.size() - 1)
                        .path("content").get(0).path("text").asText()).path("candidate");
                JsonNode evidence = candidate.path("evidenceIds");
                if (!evidence.isArray() || evidence.isEmpty()) {
                    exchange.sendResponseHeaders(422, -1);
                    return;
                }
                String decision = JSON.writeValueAsString(Map.of(
                        "recommendation", "REVIEW_REQUIRED",
                        "reason", "Synthetic OCR fixture requires manual review.",
                        "ruleIds", List.of(),
                        "evidenceIds", List.of(evidence.get(0).asText()),
                        "counterEvidenceIds", List.of(),
                        "unresolvedQuestions", List.of()));
                MODEL_CALLS.incrementAndGet();
                respond(exchange, Map.of("choices", List.of(Map.of(
                        "finish_reason", "stop", "message", Map.of("content", decision)))));
            }
        });
        fixture.start();
        String base = "http://127.0.0.1:" + fixture.getAddress().getPort();
        properties.add("app.analysis.inference-url", () -> base);
        properties.add("app.agent.model-url", () -> base + "/v1/chat/completions");
    }

    @AfterAll
    static void stopFixture() {
        if (fixture != null) {
            fixture.stop(0);
        }
    }

    @Test
    void multipartUploadPublishesAfterThreeReviewersAndFinalVoteReplayIsIdempotent()
            throws Exception {
        byte[] clip = generateClip();
        Client uploader = new Client();
        Client anonymous = new Client();
        Client admin = new Client();
        login(admin, System.getenv("BOOTSTRAP_ADMIN_USERNAME"),
                System.getenv("BOOTSTRAP_ADMIN_PASSWORD"));
        int adminVersion = admin.get("/users/me", 200).path("version").asInt();
        String adminPassword = password();
        changePassword(admin, System.getenv("BOOTSTRAP_ADMIN_PASSWORD"),
                adminPassword, adminVersion);
        admin = new Client();
        login(admin, System.getenv("BOOTSTRAP_ADMIN_USERNAME"), adminPassword);

        String uploaderPassword = password();
        uploader.post("/auth/register", Map.of("username", "e2e_uploader",
                "displayName", "E2E Uploader", "password", uploaderPassword), 201);
        login(uploader, "e2e_uploader", uploaderPassword);
        List<Client> reviewers = List.of(createReviewer(admin, 1),
                createReviewer(admin, 2), createReviewer(admin, 3));

        String videoId = upload(uploader, clip);
        String videoPath = "/videos/" + videoId;
        String playbackPath = "/public" + videoPath + "/playback-url";
        anonymous.get(playbackPath, 404);
        JsonNode task = await("successful background review task",
                () -> uploader.get(videoPath + "/review-task", 200, 404),
                value -> Set.of("SUCCEEDED", "FAILED").contains(value.path("status").asText()));
        assertEquals("SUCCEEDED", task.path("status").asText(), task::toString);
        assertTrue(MODEL_CALLS.get() > 0, "The local model must receive a candidate");
        JsonNode queueItem = await("human review case",
                () -> reviewers.getFirst().get("/human-review-cases", 200),
                value -> value.path("total").asInt() == 1).path("items").get(0);
        assertEquals(videoId, queueItem.path("videoId").asText());
        String caseId = queueItem.path("caseId").asText();
        String casePath = "/human-review-cases/" + caseId;
        Set<String> reviewerIds = new HashSet<>();

        for (int index = 0; index < reviewers.size(); index++) {
            Client reviewer = reviewers.get(index);
            JsonNode assignment = reviewer.post(casePath + "/claim",
                    Map.of("clientRequestId", requestId()), 201);
            assertEquals(index + 1, assignment.path("slot").asInt());
            assertTrue(reviewerIds.add(assignment.path("reviewerId").asText()));
            JsonNode detail = reviewer.get(casePath, 200);
            assertEquals(task.path("taskId").asText(), detail.path("taskId").asText());
            assertEquals("REVIEW_REQUIRED", detail.path("agentRecommendation").asText());
            assertTrue(detail.path("agentReviewId").isTextual());
            String decisionPath = "/human-review-assignments/"
                    + assignment.path("assignmentId").asText() + "/decision";
            Map<String, Object> vote = Map.of(
                    "clientRequestId", requestId(),
                    "assignmentVersion", assignment.path("version").asInt(),
                    "videoVersion", queueItem.path("videoVersion").asInt(),
                    "decision", "PASS", "checkedCategories", CATEGORIES, "evidence", List.of());
            JsonNode result = reviewer.post(decisionPath, vote, 200);
            if (index < reviewers.size() - 1) {
                assertEquals("PENDING_REVIEW", result.path("videoStatus").asText());
                anonymous.get(playbackPath, 404);
            } else {
                assertEquals("PUBLISHED", result.path("caseStatus").asText());
                assertEquals("PUBLISHED", result.path("videoStatus").asText());
                assertEquals(result, reviewer.post(decisionPath, vote, 200));
            }
        }

        JsonNode finalResult = admin.get(casePath + "/result", 200);
        assertEquals("PASS", finalResult.path("decision").asText());
        assertEquals("UNANIMOUS", finalResult.path("decidedBy").asText());
        assertEquals(3, finalResult.path("voteIds").size());

        JsonNode playback = anonymous.get(playbackPath, 200);
        assertEquals(videoId, playback.path("videoId").asText());
        assertTrue(playback.path("expiresAt").isTextual());
        HttpResponse<byte[]> downloaded = anonymous.http.send(
                HttpRequest.newBuilder(URI.create(playback.path("url").asText()))
                        .timeout(Duration.ofSeconds(20)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, downloaded.statusCode());
        assertArrayEquals(clip, downloaded.body());

        await("owner notification from RabbitMQ", () -> uploader.get("/notifications", 200),
                value -> value.path("total").asInt() == 1);
        assertEquals(3, jdbc.queryForObject(
                "SELECT COUNT(*) FROM human_review_votes WHERE case_id=?", Integer.class, caseId));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM human_review_decisions WHERE case_id=?", Integer.class, caseId));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM media_events WHERE event_type='REVIEW_FINALIZED' AND video_id=?",
                Integer.class, videoId));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM human_review_notifications WHERE video_id=?", Integer.class, videoId));
        System.out.printf("Publication E2E passed: video=%s case=%s modelCalls=%d votes=3 decisions=1 finalizedEvents=1 notifications=1 playbackBytes=%d%n",
                videoId, caseId, MODEL_CALLS.get(), clip.length);
    }

    private byte[] generateClip() throws Exception {
        Path clip = directory.resolve("publication-e2e.mp4");
        Process ffmpeg = new ProcessBuilder(System.getenv().getOrDefault("FFMPEG_PATH", "ffmpeg"),
                "-hide_banner", "-loglevel", "error", "-f", "lavfi",
                "-i", "testsrc2=s=1280x720:r=25", "-t", "4", "-an",
                "-c:v", "mpeg4", "-q:v", "1", "-g", "1", "-pix_fmt", "yuv420p", clip.toString())
                .inheritIO().start();
        if (!ffmpeg.waitFor(30, TimeUnit.SECONDS)) {
            ffmpeg.destroyForcibly();
            fail("FFmpeg timed out");
        }
        assertEquals(0, ffmpeg.exitValue(), "FFmpeg failed");
        return Files.readAllBytes(clip);
    }

    private String upload(Client uploader, byte[] clip) throws Exception {
        JsonNode created = uploader.post("/videos/uploads", Map.of(
                "clientRequestId", requestId(), "fileName", "publication-e2e.mp4",
                "sizeBytes", clip.length, "contentType", "video/mp4"), 201);
        int partCount = created.path("partCount").asInt();
        int partSize = created.path("partSizeBytes").asInt();
        assertTrue(partCount > 1, "Synthetic clip must exercise multiple parts");
        String path = "/videos/uploads/" + created.path("uploadId").asText();
        for (int part = 1; part <= partCount; part++) {
            int offset = (part - 1) * partSize;
            byte[] bytes = Arrays.copyOfRange(clip, offset, Math.min(offset + partSize, clip.length));
            JsonNode signed = uploader.post(path + "/parts/" + part + "/url", null, 200);
            HttpRequest.Builder put = HttpRequest.newBuilder(URI.create(signed.path("url").asText()))
                    .timeout(Duration.ofSeconds(20)).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
            signed.path("requiredHeaders").properties().forEach(header -> {
                if (!"host".equalsIgnoreCase(header.getKey())) {
                    header.getValue().forEach(value -> put.header(header.getKey(), value.asText()));
                }
            });
            assertEquals(200, uploader.http.send(put.build(), HttpResponse.BodyHandlers.discarding())
                    .statusCode(), "MinIO rejected part " + part);
        }
        uploader.post(path + "/complete", null, 202);
        JsonNode ready = await("upload READY", () -> uploader.get(path, 200),
                value -> Set.of("READY", "FAILED").contains(value.path("status").asText()));
        assertEquals("READY", ready.path("status").asText(), ready::toString);
        return ready.path("videoId").asText();
    }

    private Client createReviewer(Client admin, int number) throws Exception {
        String name = "e2e_reviewer_" + number;
        String initialPassword = password();
        JsonNode created = admin.post("/admin/users", Map.of("username", name,
                "displayName", "E2E Reviewer " + number, "role", "REVIEWER",
                "initialPassword", initialPassword), 201);
        Client reviewer = new Client();
        login(reviewer, name, initialPassword);
        String newPassword = password();
        changePassword(reviewer, initialPassword, newPassword, created.path("version").asInt());
        reviewer = new Client();
        login(reviewer, name, newPassword);
        return reviewer;
    }

    private void login(Client client, String username, String password) throws Exception {
        client.post("/auth/login", Map.of("username", username, "password", password), 200);
    }

    private void changePassword(Client client, String current, String next, int version)
            throws Exception {
        client.post("/users/me/password", Map.of("currentPassword", current,
                "newPassword", next, "version", version), 200);
    }

    private static String password() {
        return "Publication-E2e-" + requestId();
    }

    private static String requestId() {
        return UUID.randomUUID().toString();
    }

    private static void respond(HttpExchange exchange, Object response) throws IOException {
        byte[] body = JSON.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    private static JsonNode await(String description, CheckedRead read, Predicate<JsonNode> done)
            throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(100).toNanos();
        JsonNode last;
        do {
            last = read.get();
            if (done.test(last)) {
                return last;
            }
            Thread.sleep(500);
        } while (System.nanoTime() < deadline);
        return fail("Timed out waiting for " + description + ": " + last);
    }

    @FunctionalInterface
    private interface CheckedRead {
        JsonNode get() throws Exception;
    }

    private final class Client {
        private final HttpClient http = HttpClient.newBuilder()
                .cookieHandler(new CookieManager()).connectTimeout(Duration.ofSeconds(5)).build();

        private JsonNode get(String path, int... expected) throws Exception {
            return call(path, HttpRequest.Builder::GET, expected);
        }

        private JsonNode post(String path, Object body, int expected) throws Exception {
            String token = get("/auth/csrf", 200).path("token").asText();
            return call(path, request -> request.header("X-CSRF-TOKEN", token).POST(
                    body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                    .header("Content-Type", "application/json"), expected);
        }

        private JsonNode call(String path, RequestMethod method, int... expected) throws Exception {
            HttpRequest.Builder request = HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/v1" + path))
                    .timeout(Duration.ofSeconds(20)).header("Accept", "application/json");
            HttpResponse<String> response = http.send(method.apply(request).build(),
                    HttpResponse.BodyHandlers.ofString());
            for (int status : expected) {
                if (status == response.statusCode()) {
                    return JSON.readTree(response.body()).path("data");
                }
            }
            return fail(path + " returned HTTP " + response.statusCode() + ": " + response.body());
        }
    }

    @FunctionalInterface
    private interface RequestMethod {
        HttpRequest.Builder apply(HttpRequest.Builder request) throws IOException;
    }
}
