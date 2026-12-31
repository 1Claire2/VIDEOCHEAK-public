package com.videocheak.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AgentModelClientTest {
    @Test
    void distinguishesRejectedRequestsFromTemporaryProviderFailure()
            throws Exception {
        ObjectMapper json = new ObjectMapper();
        java.util.concurrent.atomic.AtomicInteger status =
                new java.util.concurrent.atomic.AtomicInteger(400);
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "provider error".getBytes(
                    java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            AgentModelClient client = new AgentModelClient(json,
                    "http://127.0.0.1:" + server.getAddress().getPort()
                            + "/chat/completions", "test-model", "");
            var candidate = Map.<String, Object>of("candidateId", "1");
            assertEquals("MODEL_REQUEST_REJECTED", assertThrows(
                    AgentReviewService.AgentFailureException.class,
                    () -> client.assess(candidate, List.of(), List.of(), null))
                    .code);
            status.set(413);
            assertEquals("MODEL_REQUEST_TOO_LARGE", assertThrows(
                    AgentReviewService.AgentFailureException.class,
                    () -> client.assess(candidate, List.of(), List.of(), null))
                    .code);
            status.set(503);
            assertEquals("MODEL_UNAVAILABLE", assertThrows(
                    AgentReviewService.AgentFailureException.class,
                    () -> client.assess(candidate, List.of(), List.of(), null))
                    .code);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void contentReviewHttp400IsNotRetriedOrTreatedAsProviderOutage()
            throws Exception {
        ObjectMapper json = new ObjectMapper();
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            byte[] body = json.writeValueAsBytes(Map.of("error", Map.of(
                    "type", "invalid_request_error",
                    "code", "invalid_request_error",
                    "message", "Content Exists Risk")));
            exchange.sendResponseHeaders(400, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            AgentModelClient client = new AgentModelClient(json,
                    "http://127.0.0.1:" + server.getAddress().getPort()
                            + "/chat/completions", "test-model", "");
            var error = assertThrows(
                    AgentReviewService.AgentFailureException.class,
                    () -> client.assess(Map.of("candidateId", "110"),
                            List.of(), List.of(), null));
            assertEquals("MODEL_CONTENT_FILTERED", error.code);
            assertEquals(1, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reportsContentFilteringWithoutRetry()
            throws Exception {
        ObjectMapper json = new ObjectMapper();
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            calls.incrementAndGet();
            byte[] body = json.writeValueAsBytes(Map.of(
                    "choices", List.of(Map.of("finish_reason", "content_filter",
                            "message", Map.of("content", "")))));
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            AgentModelClient client = new AgentModelClient(json,
                    "http://127.0.0.1:" + server.getAddress().getPort()
                            + "/chat/completions", "test-model", "");
            var error = assertThrows(
                    AgentReviewService.AgentFailureException.class,
                    () -> client.assess(Map.of("candidateId", "1"),
                            List.of(), List.of(), null));
            assertEquals("MODEL_CONTENT_FILTERED", error.code);
            assertEquals(1, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesBlankJsonOnceAndRequestsJsonMode() throws Exception {
        ObjectMapper json = new ObjectMapper();
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            JsonNode request = json.readTree(exchange.getRequestBody());
            assertEquals("json_object", request.path("response_format")
                    .path("type").asText());
            String content = calls.incrementAndGet() == 1
                    ? "   "
                    : "{\"recommendation\":\"REVIEW_REQUIRED\",\"reason\":\"待人工复核\","
                    + "\"ruleIds\":[],\"evidenceIds\":[],\"counterEvidenceIds\":[],"
                    + "\"exceptionConsidered\":null,\"unresolvedQuestions\":[]}";
            byte[] body = json.writeValueAsBytes(Map.of(
                    "choices", List.of(Map.of(
                            "finish_reason", "stop",
                            "message", Map.of("content", content))),
                    "usage", Map.of("prompt_tokens", 10,
                            "completion_tokens", 20)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            AgentModelClient client = new AgentModelClient(json,
                    "http://127.0.0.1:" + server.getAddress().getPort()
                            + "/chat/completions", "test-model", "");
            var result = client.assess(Map.of("candidateId", "1"),
                    List.of(), List.of(), null);
            assertEquals("REVIEW_REQUIRED",
                    result.decision().path("recommendation").asText());
            assertEquals(2, calls.get());
            assertTrue(result.outputTokens() > 0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void truncatedOutputRetriesOnceWithLargerBudget() throws Exception {
        ObjectMapper json = new ObjectMapper();
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            JsonNode request = json.readTree(exchange.getRequestBody());
            int attempt = calls.incrementAndGet();
            assertEquals(attempt == 1 ? 3000 : 6000,
                    request.path("max_tokens").asInt());
            String content = attempt == 1 ? "" :
                    "{\"recommendation\":\"REVIEW_REQUIRED\"}";
            byte[] body = json.writeValueAsBytes(Map.of(
                    "choices", List.of(Map.of(
                            "finish_reason", attempt == 1 ? "length" : "stop",
                            "message", Map.of("content", content)))));
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            AgentModelClient client = new AgentModelClient(json,
                    "http://127.0.0.1:" + server.getAddress().getPort()
                            + "/chat/completions", "test-model", "");
            var result = client.assess(Map.of("candidateId", "1"),
                    List.of(), List.of(), null);
            assertEquals("REVIEW_REQUIRED", result.decision()
                    .path("recommendation").asText());
            assertEquals(2, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void repeatedTruncatedOutputHasDistinctFailureCode() throws Exception {
        ObjectMapper json = new ObjectMapper();
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            byte[] body = json.writeValueAsBytes(Map.of(
                    "choices", List.of(Map.of("finish_reason", "length",
                            "message", Map.of("content", "")))));
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            AgentModelClient client = new AgentModelClient(json,
                    "http://127.0.0.1:" + server.getAddress().getPort()
                            + "/chat/completions", "test-model", "");
            var error = assertThrows(
                    AgentReviewService.AgentFailureException.class,
                    () -> client.assess(Map.of("candidateId", "1"),
                            List.of(), List.of(), null));
            assertEquals("MODEL_OUTPUT_TRUNCATED", error.code);
            assertEquals(2, calls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsExactAllowedIdsForCorrection() throws Exception {
        ObjectMapper json = new ObjectMapper();
        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            JsonNode request = json.readTree(exchange.getRequestBody());
            JsonNode user = request.path("messages").path(1).path("content")
                    .path(0).path("text");
            JsonNode input = json.readTree(user.asText());
            assertEquals("143", input.path("outputCorrection")
                    .path("validEvidenceIds").path(0).asText());
            assertEquals("869", input.path("nearbyContext")
                    .path(0).path("evidenceId").asText());
            String content = "{\"recommendation\":\"ALLOW\",\"reason\":\"防诈说明\","
                    + "\"ruleIds\":[\"EX_ANTIFRAUD\"],\"evidenceIds\":[\"143\"],"
                    + "\"counterEvidenceIds\":[],\"exceptionConsidered\":\"防诈引用\","
                    + "\"unresolvedQuestions\":[]}";
            byte[] body = json.writeValueAsBytes(Map.of(
                    "choices", List.of(Map.of("finish_reason", "stop",
                            "message", Map.of("content", content)))));
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            AgentModelClient client = new AgentModelClient(json,
                    "http://127.0.0.1:" + server.getAddress().getPort()
                            + "/chat/completions", "test-model", "");
            var correction = Map.<String, Object>of(
                    "validEvidenceIds", List.of("143"),
                    "validRuleIds", List.of("EX_ANTIFRAUD"));
            var result = client.assess(Map.of("evidenceIds", List.of("143")),
                    List.of(Map.of("evidenceId", "869")), List.of(),
                    null, correction);
            assertEquals("ALLOW", result.decision()
                    .path("recommendation").asText());
        } finally {
            server.stop(0);
        }
    }
}
