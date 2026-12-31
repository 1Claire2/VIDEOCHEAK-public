package com.videocheak.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoRow;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
public class AdEvidenceProcessor {
    private static final Logger log = LoggerFactory.getLogger(AdEvidenceProcessor.class);
    private static final long CHUNK_MS = 60_000;
    private static final long SHORT_VIDEO_FRAME_MS = 2_000;
    private static final long LONG_VIDEO_FRAME_MS = 5_000;
    private static final long LONG_VIDEO_THRESHOLD_MS = 120_000;
    private static final Pattern FRAME_TIMESTAMP = Pattern.compile(
            "showinfo.*\\bn:\\s*\\d+.*\\bpts_time:\\s*(-?[0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern CONTACT = Pattern.compile(
            "微信|qq|vx|v信|公众号|手机号|电话|联系方式|微信群|加v|\\+v|v我|主页有微|私信我");
    private static final Pattern CTA = Pattern.compile(
            "加v|\\+v|v我|主页有微|私信我|加我|联系我|找我|进群|扫码联系");
    private static final Pattern EXTERNAL = Pattern.compile(
            "下载.{0,30}(?:app|应用程序|客户端)|(?:免费|立即|赶快|点击).{0,8}下载"
                    + "|领取福利|外部渠道|站外|扫码领取|去.{0,15}领取");
    private static final Pattern OUTBOUND_ACTION = Pattern.compile(
            "关注|访问|前往|登录|打开|进入|点击|下载|上传|提交|发送|领取|注册"
                    + "|查看更多|查看详情|visit|submit|upload|download|follow|goto|send|open");
    private static final Pattern OUTBOUND_DESTINATION = Pattern.compile(
            "网站|官网|网址|网页|应用程序|手机应用|客户端|website|webpage|app"
                    + "|(?<![a-z0-9@-])(?:[a-z0-9-]+\\.)+[a-z]{2,}(?![a-z0-9-])");
    private static final int OUTBOUND_MAX_GAP = 80;
    private static final Pattern ADDRESS = Pattern.compile(
            "到店|门店地址|线下交易|来店|地址[:：]|路\\d+号|街\\d+号");
    private static final Pattern MARKETING = Pattern.compile(
            "返现|涨粉|提升流量|流量扶持|现金奖励");

    private final MediaStorage storage;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();
    private final String ffmpeg;
    private final URI ocrUri;
    private final URI asrUri;

    public AdEvidenceProcessor(
            MediaStorage storage, ObjectMapper json,
            @Value("${app.analysis.ffmpeg:ffmpeg}") String ffmpeg,
            @Value("${app.analysis.inference-url:http://127.0.0.1:8091}") String inferenceUrl) {
        this.storage = storage;
        this.json = json;
        this.ffmpeg = ffmpeg;
        this.ocrUri = URI.create(inferenceUrl + "/ocr");
        this.asrUri = URI.create(inferenceUrl + "/asr");
    }

    public Result process(VideoRow video) throws IOException, InterruptedException {
        List<Hit> hits = new ArrayList<>();
        List<Coverage> coverage = new ArrayList<>();
        List<Context> contexts = new ArrayList<>();
        Map<String, Long> imageSeen = new HashMap<>();
        Map<String, Long> contextSeen = new HashMap<>();
        boolean hasAudio = video.audioTracks != null
                && !video.audioTracks.isBlank()
                && !"[]".equals(video.audioTracks);
        long frameInterval = video.durationMs > LONG_VIDEO_THRESHOLD_MS
                ? LONG_VIDEO_FRAME_MS : SHORT_VIDEO_FRAME_MS;

        for (long start = 0; start < video.durationMs; start += CHUNK_MS) {
            long end = Math.min(start + CHUNK_MS, video.durationMs);
            String visual = "COMPLETE";
            String audio = hasAudio ? "COMPLETE" : "NOT_APPLICABLE";
            String code = "COMPLETE";
            String failure = null;
            Path work = Files.createTempDirectory("videocheak-ad-");
            try {
                long visualStarted = System.nanoTime();
                try {
                    scanFrames(video.objectKey, start, end, work, hits, contexts,
                            imageSeen, contextSeen, frameInterval, true, null);
                    log.info("Analysis visual completed video={} interval={}-{} elapsedMs={}",
                            video.id, start, end, elapsedMs(visualStarted));
                } catch (IOException error) {
                    log.warn("Video visual analysis failed video={} interval={}-{} elapsedMs={}",
                            video.id, start, end, elapsedMs(visualStarted), error);
                    visual = "FAILED";
                    code = "FAILED";
                    failure = error instanceof InferenceException
                            ? "OCR_UNAVAILABLE" : "MEDIA_DECODE_FAILED";
                }
                if (hasAudio) {
                    long audioStarted = System.nanoTime();
                    try {
                        scanAudio(storage.readUrl(video.objectKey), start, end,
                                work, hits, contexts);
                        log.info("Analysis audio completed video={} interval={}-{} elapsedMs={}",
                                video.id, start, end, elapsedMs(audioStarted));
                    } catch (IOException error) {
                        log.warn("Video audio analysis failed video={} interval={}-{} elapsedMs={}",
                                video.id, start, end, elapsedMs(audioStarted), error);
                        audio = "FAILED";
                        failure = failure == null
                                ? error instanceof InferenceException
                                ? "ASR_UNAVAILABLE" : "MEDIA_DECODE_FAILED"
                                : failure;
                    }
                }
            } finally {
                cleanDirectory(work);
            }
            coverage.add(new Coverage(start, end, visual, audio, code, failure));
        }
        return new Result(hits, coverage, contexts);
    }

    public WindowInspection inspectWindow(VideoRow video, long start, long end)
            throws IOException, InterruptedException {
        if (start < 0 || end <= start || end > video.durationMs
                || end - start > 30_000) {
            throw new IllegalArgumentException("Inspection window invalid");
        }
        List<Hit> hits = new ArrayList<>();
        List<Context> contexts = new ArrayList<>();
        List<FrameSnapshot> snapshots = new ArrayList<>();
        Map<String, Long> imageSeen = new HashMap<>();
        Map<String, Long> contextSeen = new HashMap<>();
        boolean hasAudio = video.audioTracks != null
                && !video.audioTracks.isBlank()
                && !"[]".equals(video.audioTracks);
        String visual = "COMPLETE";
        String audio = hasAudio ? "COMPLETE" : "NOT_APPLICABLE";
        String code = "COMPLETE";
        String failure = null;
        Path work = Files.createTempDirectory("videocheak-inspect-");
        try {
            try {
                scanFrames(video.objectKey, start, end, work, hits, contexts,
                        imageSeen, contextSeen, 500, false, snapshots);
            } catch (IOException error) {
                visual = "FAILED";
                code = "FAILED";
                failure = error instanceof InferenceException
                        ? "OCR_UNAVAILABLE" : "MEDIA_DECODE_FAILED";
            }
            if (hasAudio) {
                try {
                    scanAudio(storage.readUrl(video.objectKey), start, end,
                            work, hits, contexts);
                } catch (IOException error) {
                    audio = "FAILED";
                    if (failure == null) {
                        failure = error instanceof InferenceException
                                ? "ASR_UNAVAILABLE" : "MEDIA_DECODE_FAILED";
                    }
                }
            }
        } finally {
            cleanDirectory(work);
        }
        Coverage coverage = new Coverage(start, end, visual, audio, code,
                failure);
        return new WindowInspection(new Result(hits, List.of(coverage),
                contexts), snapshots);
    }

    private void scanFrames(String objectKey, long start, long end, Path work,
                            List<Hit> hits, List<Context> contexts,
                            Map<String, Long> imageSeen,
                            Map<String, Long> contextSeen,
                            long intervalMs, boolean expandSuspicious,
                            List<FrameSnapshot> snapshots)
            throws IOException, InterruptedException {
        List<TimedFrame> frames = extractFrames(storage.readUrl(objectKey),
                start, end, work,
                intervalMs, Duration.ofMinutes(3));
        if (frames.isEmpty()) {
            throw new MediaDecodeException("No frames extracted");
        }
        List<Long> suspicious = new ArrayList<>();
        int maxDenseWindows = intervalMs > SHORT_VIDEO_FRAME_MS ? 1 : 8;
        for (TimedFrame frame : frames) {
            long at = frame.atMs();
            if (snapshots != null && (snapshots.isEmpty()
                    || at - snapshots.getLast().atMs() >= 2_000)) {
                snapshots.add(new FrameSnapshot(at,
                        Files.readAllBytes(frame.path())));
            }
            if (scanFrame(frame.path(), at,
                    Math.min(at + intervalMs, end), hits, contexts,
                    imageSeen, contextSeen)
                    && expandSuspicious
                    && suspicious.stream().noneMatch(old -> Math.abs(old - at) < 5_000)
                    && suspicious.size() < maxDenseWindows) {
                suspicious.add(at);
            }
        }
        if (!expandSuspicious) {
            return;
        }
        int window = 0;
        for (long at : suspicious) {
            long denseStart = Math.max(start, at - 2_000);
            long denseEnd = Math.min(end, at + 3_000);
            Path dense = work.resolve("dense-" + window++);
            Files.createDirectory(dense);
            List<TimedFrame> detailed = extractFrames(storage.readUrl(objectKey), denseStart,
                    denseEnd, dense, 500, Duration.ofMinutes(1));
            for (TimedFrame frame : detailed) {
                long when = frame.atMs();
                scanFrame(frame.path(), when,
                        Math.min(when + 500L, denseEnd), hits, contexts,
                        imageSeen, contextSeen);
            }
        }
    }

    private List<TimedFrame> extractFrames(String source, long start, long end,
                                           Path work, long intervalMs,
                                           Duration timeout)
            throws IOException, InterruptedException {
        Path log = work.resolve("frame-timestamps.log");
        String interval = seconds(intervalMs);
        String filter = "select='isnan(prev_selected_t)+gte(t-prev_selected_t,"
                + interval + ")',scale='min(1280,iw)':-2,showinfo";
        runWithLog(List.of(ffmpeg, "-hide_banner", "-loglevel", "info",
                "-nostdin", "-y", "-ss", seconds(start), "-i", source,
                "-t", seconds(end - start), "-vf", filter,
                "-fps_mode", "vfr", "-q:v", "3",
                work.resolve("frame-%05d.jpg").toString()), timeout, log);

        List<Path> images;
        try (var files = Files.list(work)) {
            images = files.filter(path -> path.getFileName().toString()
                            .matches("frame-\\d+\\.jpg"))
                    .sorted().toList();
        }
        List<Long> timestamps = new ArrayList<>();
        for (String line : Files.readAllLines(log)) {
            Matcher match = FRAME_TIMESTAMP.matcher(line);
            if (match.find()) {
                long at = start + Math.round(
                        Double.parseDouble(match.group(1)) * 1_000);
                if (at >= start && at < end) {
                    timestamps.add(at);
                }
            }
        }
        if (images.size() != timestamps.size()) {
            throw new MediaDecodeException("Frame timestamps unavailable: images="
                    + images.size() + ", timestamps=" + timestamps.size());
        }
        List<TimedFrame> frames = new ArrayList<>();
        for (int i = 0; i < images.size(); i++) {
            frames.add(new TimedFrame(images.get(i), timestamps.get(i)));
        }
        return frames;
    }

    private boolean scanFrame(Path frame, long at, long until, List<Hit> hits,
                              List<Context> contexts,
                              Map<String, Long> imageSeen,
                              Map<String, Long> contextSeen)
            throws IOException, InterruptedException {
        byte[] image = Files.readAllBytes(frame);
        JsonNode response = infer(ocrUri, "image/jpeg", image);
        boolean suspicious = false;
        List<String> textLines = new ArrayList<>();
        for (JsonNode line : response.path("lines")) {
            String raw = line.path("text").asText("");
            if (raw.isBlank()) {
                continue;
            }
            textLines.add(raw);
            String normalized = normalize(raw);
            String contextKey = "OCR:" + normalized;
            Long previous = contextSeen.get(contextKey);
            if (previous == null || at - previous >= 10_000) {
                contexts.add(new Context("OCR", at, until, raw, normalized,
                        box(line.path("box")),
                        line.path("confidence").asDouble(0), "paddleocr"));
                contextSeen.put(contextKey, at);
            }
            Set<String> found = types(raw);
            if (!found.isEmpty()) {
                hits.add(new Hit("OCR", at, until, raw, normalized,
                        box(line.path("box")),
                        line.path("confidence").asDouble(0),
                        "paddleocr", found,
                        retainImage(contextKey, at,
                                image, imageSeen)));
                suspicious = true;
            }
        }
        if (textLines.size() > 1) {
            String combined = String.join(" ", textLines);
            if (combined.length() <= 2_000) {
                Set<String> combinedTypes = types(combined);
                if (!combinedTypes.isEmpty()) {
                    suspicious = true;
                    hits.add(new Hit("OCR", at, until, combined,
                            normalize(combined), null, 0.0, "paddleocr",
                            combinedTypes, retainImage("OCR:" + normalize(combined),
                                    at, image, imageSeen)));
                }
            }
        }
        try {
            BufferedImage buffered = ImageIO.read(frame.toFile());
            if (buffered != null) {
                var bitmap = new BinaryBitmap(new HybridBinarizer(
                        new BufferedImageLuminanceSource(buffered)));
                String decoded = new MultiFormatReader().decode(bitmap).getText();
                hits.add(new Hit("CODE", at, until, decoded,
                        normalize(decoded), null, 1.0,
                        "zxing", Set.of("CODE"),
                        retainImage("CODE:" + normalize(decoded), at,
                                image, imageSeen)));
                suspicious = true;
            }
        } catch (com.google.zxing.NotFoundException ignored) {
            // An undecodable code is not evidence that no code is present.
        }
        return suspicious;
    }

    private static byte[] retainImage(String key, long at, byte[] image,
                                      Map<String, Long> seen) {
        Long previous = seen.get(key);
        if (previous != null && at >= previous && at - previous < 30_000) {
            return null;
        }
        seen.put(key, at);
        return image;
    }

    private void scanAudio(String source, long start, long end, Path work,
                           List<Hit> hits, List<Context> contexts)
            throws IOException, InterruptedException {
        Path audio = work.resolve("speech.wav");
        run(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                "-ss", seconds(start), "-i", source, "-t", seconds(end - start),
                "-vn", "-ac", "1", "-ar", "16000", audio.toString()),
                Duration.ofMinutes(3));
        JsonNode response = infer(asrUri, "audio/wav", Files.readAllBytes(audio));
        for (JsonNode segment : response.path("segments")) {
            String raw = segment.path("text").asText("");
            if (raw.isBlank()) {
                continue;
            }
            long from = Math.max(start, start + segment.path("startMs").asLong());
            long to = Math.min(end, start + segment.path("endMs").asLong());
            String normalized = normalize(raw);
            Double confidence = segment.hasNonNull("confidence")
                    ? segment.get("confidence").asDouble() : null;
            contexts.add(new Context("ASR", from, Math.max(from + 1, to),
                    raw, normalized, null, confidence, "funasr"));
            Set<String> types = types(raw);
            if (types.isEmpty()) {
                continue;
            }
            hits.add(new Hit("ASR", from, Math.max(from + 1, to), raw,
                    normalized, null, confidence,
                    "funasr", types, null));
        }
    }

    private JsonNode infer(URI endpoint, String type, byte[] body) throws IOException,
            InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", type)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        HttpResponse<byte[]> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException error) {
            throw new InferenceException("Inference service unavailable", error);
        }
        if (response.statusCode() != 200 || response.body().length > 2_000_000) {
            throw new InferenceException("Inference service failed");
        }
        try {
            return json.readTree(response.body());
        } catch (IOException error) {
            throw new InferenceException("Inference response invalid");
        }
    }

    private static long elapsedMs(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    private static void run(List<String> command, Duration timeout)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(timeout.toSeconds(), TimeUnit.SECONDS)) {
                throw new MediaDecodeException("FFmpeg timeout");
            }
            if (process.exitValue() != 0) {
                throw new MediaDecodeException("FFmpeg failed");
            }
        } finally {
            process.destroyForcibly();
        }
    }

    private static void runWithLog(List<String> command, Duration timeout,
                                   Path errorLog)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command)
                .redirectError(errorLog.toFile()).start();
        try {
            if (!process.waitFor(timeout.toSeconds(), TimeUnit.SECONDS)) {
                throw new MediaDecodeException("FFmpeg timeout");
            }
            if (process.exitValue() != 0) {
                throw new MediaDecodeException("FFmpeg failed");
            }
        } finally {
            process.destroyForcibly();
        }
    }

    private static void cleanDirectory(Path work) throws IOException {
        try (var files = Files.walk(work)) {
            files.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Temporary files are best-effort cleanup after processing.
                }
            });
        }
    }

    private static String seconds(long ms) {
        return String.format(java.util.Locale.ROOT, "%.3f", ms / 1000.0);
    }

    static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[\\s.,，。:：_\\-]+", "");
    }

    static Set<String> types(String raw) {
        String value = normalize(raw);
        Set<String> found = new LinkedHashSet<>();
        if (PHONE.matcher(value).find() || CONTACT.matcher(value).find()) {
            found.add("CONTACT");
        }
        if (CTA.matcher(value).find()) {
            found.add("OFF_PLATFORM_CTA");
        }
        if (EXTERNAL.matcher(value).find() || outboundInvite(raw)) {
            found.add("EXTERNAL_CHANNEL");
        }
        if (ADDRESS.matcher(value).find()) {
            found.add("OFFLINE_ADDRESS");
        }
        if (MARKETING.matcher(value).find()) {
            found.add("MARKETING_PROMISE");
        }
        return found;
    }

    private static boolean outboundInvite(String raw) {
        String value = Normalizer.normalize(raw, Normalizer.Form.NFKC)
                .toLowerCase(java.util.Locale.ROOT)
                .replaceAll("\\s+", "");
        Matcher actions = OUTBOUND_ACTION.matcher(value);
        while (actions.find()) {
            Matcher destinations = OUTBOUND_DESTINATION.matcher(value);
            while (destinations.find()) {
                int gap = Math.max(0, Math.max(
                        destinations.start() - actions.end(),
                        actions.start() - destinations.end()));
                if (gap <= OUTBOUND_MAX_GAP) {
                    return true;
                }
            }
        }
        return false;
    }

    private static double[] box(JsonNode value) {
        if (!value.isArray() || value.size() != 4) {
            return null;
        }
        return new double[]{value.get(0).asDouble(), value.get(1).asDouble(),
                value.get(2).asDouble(), value.get(3).asDouble()};
    }

    public record Hit(String source, long startMs, long endMs, String rawText,
                      String normalizedText, double[] box, Double confidence,
                      String modelVersion, Set<String> types, byte[] image) { }
    public record Coverage(long startMs, long endMs, String visualStatus,
                           String audioStatus, String codeStatus, String failureCode) { }
    public record Context(String source, long startMs, long endMs,
                          String rawText, String normalizedText, double[] box,
                          Double confidence, String modelVersion) { }
    public record Result(List<Hit> hits, List<Coverage> coverage,
                         List<Context> contexts) { }
    public record FrameSnapshot(long atMs, byte[] jpeg) { }
    public record WindowInspection(Result result,
                                   List<FrameSnapshot> snapshots) { }
    private record TimedFrame(Path path, long atMs) { }
    private static final class MediaDecodeException extends IOException {
        MediaDecodeException(String message) { super(message); }
    }
    private static final class InferenceException extends IOException {
        InferenceException(String message) { super(message); }
        InferenceException(String message, Throwable cause) { super(message, cause); }
    }
}
