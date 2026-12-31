package com.videocheak.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoRow;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AdEvidenceProcessorTest {
    @TempDir Path temp;
    @Test
    void detectsSeparatedContactAndCallToAction() {
        assertEquals(Set.of("CONTACT"),
                AdEvidenceProcessor.types("微信号：abc_123"));
        assertTrue(AdEvidenceProcessor.types("主页有微，+V 领福利")
                .containsAll(Set.of("CONTACT", "OFF_PLATFORM_CTA")));
        assertTrue(AdEvidenceProcessor.types("下载 XX APP 领取福利")
                .contains("EXTERNAL_CHANNEL"));
        assertTrue(AdEvidenceProcessor.types("赶快来下载免费的VOA新闻应用程序")
                .contains("EXTERNAL_CHANNEL"));
        assertTrue(AdEvidenceProcessor.types("免费下载")
                .contains("EXTERNAL_CHANNEL"));
    }

    @Test
    void objectiveContactIsStillEvidenceForContextReview() {
        assertTrue(AdEvidenceProcessor.types("包装客服电话：13800138000")
                .contains("CONTACT"));
        assertTrue(AdEvidenceProcessor.types("返现并帮助涨粉")
                .contains("MARKETING_PROMISE"));
    }

    @Test
    void detectsOutboundInvitationWithDestinationButNotBareBranding() {
        assertTrue(AdEvidenceProcessor.types("更多报道请关注 voachinese.com")
                .contains("EXTERNAL_CHANNEL"));
        assertTrue(AdEvidenceProcessor.types(
                "你也可以将视频上传到某手机应用程序")
                .contains("EXTERNAL_CHANNEL"));
        assertTrue(AdEvidenceProcessor.types("请通过官网提交问题")
                .contains("EXTERNAL_CHANNEL"));
        assertTrue(AdEvidenceProcessor.types(
                "Visit example.org to submit your video")
                .contains("EXTERNAL_CHANNEL"));
        assertEquals(Set.of(),
                AdEvidenceProcessor.types("产品包装印有 example.org"));
        assertEquals(Set.of(),
                AdEvidenceProcessor.types("这款应用程序提供产品信息"));
    }

    @Test
    void combinesSeparateOcrLinesBeforeDecidingOutboundInvitation()
            throws Exception {
        String ffmpeg = System.getenv().getOrDefault("FFMPEG_PATH", "ffmpeg");
        try {
            Assumptions.assumeTrue(new ProcessBuilder(ffmpeg, "-version")
                    .start().waitFor() == 0);
        } catch (java.io.IOException missing) {
            Assumptions.abort("FFmpeg unavailable");
        }
        Path videoFile = temp.resolve("outbound.mp4");
        int generated = new ProcessBuilder(ffmpeg, "-hide_banner", "-loglevel",
                "error", "-y", "-f", "lavfi", "-i",
                "color=c=white:s=320x240:d=2", videoFile.toString())
                .start().waitFor();
        assertEquals(0, generated);

        HttpServer server = HttpServer.create(
                new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ocr", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = ("{\"lines\":["
                    + "{\"text\":\"更多报道请关注\",\"confidence\":0.9},"
                    + "{\"text\":\"example.org\",\"confidence\":0.9}]}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        try {
            MediaStorage storage = mock(MediaStorage.class);
            when(storage.readUrl("outbound")).thenReturn(videoFile.toString());
            VideoRow video = new VideoRow();
            video.objectKey = "outbound";
            video.durationMs = 2_000L;
            video.audioTracks = "[]";
            AdEvidenceProcessor processor = new AdEvidenceProcessor(storage,
                    new ObjectMapper(), ffmpeg,
                    "http://127.0.0.1:" + server.getAddress().getPort());

            AdEvidenceProcessor.Result result = processor.process(video);

            assertTrue(result.hits().stream().anyMatch(hit ->
                    hit.types().contains("EXTERNAL_CHANNEL")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void extractsFramesAndAudioWithTimedEvidence() throws Exception {
        String ffmpeg = System.getenv().getOrDefault("FFMPEG_PATH", "ffmpeg");
        try {
            Assumptions.assumeTrue(new ProcessBuilder(ffmpeg, "-version")
                    .start().waitFor() == 0);
        } catch (java.io.IOException missing) {
            Assumptions.abort("FFmpeg unavailable");
        }
        Path videoFile = temp.resolve("sample.mp4");
        int generated = new ProcessBuilder(ffmpeg, "-hide_banner", "-loglevel",
                "error", "-y", "-f", "lavfi", "-i",
                "color=c=white:s=320x240:d=4", "-f", "lavfi", "-i",
                "sine=frequency=1000:duration=4", "-shortest",
                videoFile.toString()).start().waitFor();
        assertEquals(0, generated);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ocr", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"lines\":[{\"text\":\"微信号abc123\",\"confidence\":0.9,\"box\":[0.1,0.2,0.3,0.1]},{\"text\":\"普通产品介绍\",\"confidence\":0.8,\"box\":[0.1,0.4,0.3,0.1]}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.createContext("/asr", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"segments\":[{\"startMs\":0,\"endMs\":400,\"text\":\"欢迎收看\"},{\"startMs\":500,\"endMs\":1500,\"text\":\"加V领福利\"}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            MediaStorage storage = mock(MediaStorage.class);
            when(storage.readUrl("sample")).thenReturn(videoFile.toString());
            VideoRow video = new VideoRow();
            video.objectKey = "sample";
            video.durationMs = 4_000L;
            video.audioTracks = "[{\"index\":1}]";
            AdEvidenceProcessor processor = new AdEvidenceProcessor(storage,
                    new ObjectMapper(), ffmpeg,
                    "http://127.0.0.1:" + server.getAddress().getPort());

            AdEvidenceProcessor.Result result = processor.process(video);

            verify(storage, atLeast(3)).readUrl("sample");

            assertEquals("COMPLETE", result.coverage().getFirst().visualStatus(),
                    result.coverage().toString());
            assertEquals("COMPLETE", result.coverage().getFirst().audioStatus());
            assertTrue(result.hits().stream().anyMatch(hit ->
                    hit.source().equals("OCR") && hit.startMs() < 4_000));
            assertTrue(result.hits().stream().anyMatch(hit ->
                    hit.source().equals("ASR") && hit.startMs() == 500));
            assertTrue(result.contexts().stream().anyMatch(context ->
                    context.source().equals("OCR")
                            && context.rawText().equals("普通产品介绍")));
            assertTrue(result.contexts().stream().anyMatch(context ->
                    context.source().equals("ASR")
                            && context.rawText().equals("欢迎收看")));
            assertTrue(result.hits().stream().filter(hit ->
                    hit.source().equals("ASR"))
                    .allMatch(hit -> hit.confidence() == null));

            AdEvidenceProcessor.WindowInspection inspection =
                    processor.inspectWindow(video, 0, 2_000);
            assertEquals("COMPLETE",
                    inspection.result().coverage().getFirst().visualStatus());
            assertTrue(inspection.snapshots().stream().anyMatch(frame ->
                    frame.atMs() < 2_000 && frame.jpeg().length > 0));
            assertTrue(inspection.result().contexts().stream().anyMatch(
                    context -> context.rawText().equals("普通产品介绍")));
        } finally {
            server.stop(0);
        }
    }
}
