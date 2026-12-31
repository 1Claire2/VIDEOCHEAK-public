package com.videocheak.media;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Benchmark-only 10-second polling loop. Processes only the upload ID in the
 * control file, so enabling this worker cannot pick up historical DB tasks.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {"spring.rabbitmq.listener.simple.auto-startup=false",
                "app.scheduling.enabled=false"})
class BackendUpload20mPollingIT {
    @Autowired MediaWorker worker;

    @Test
    void pollNamedUploadUntilStopped() throws Exception {
        Path control = Path.of(System.getenv("TEST_POLL_CONTROL"));
        Path ready = Path.of(System.getenv("TEST_POLL_READY"));
        Files.writeString(ready, "READY\n", StandardCharsets.UTF_8);
        Instant deadline = Instant.now().plus(Duration.ofHours(4));

        while (Instant.now().isBefore(deadline)) {
            String value = Files.readString(control, StandardCharsets.UTF_8).trim();
            if ("STOP".equals(value)) {
                return;
            }
            if (!value.isBlank()) {
                String uploadId = UUID.fromString(value).toString();
                worker.processUpload(uploadId);
            }
            Thread.sleep(10_000);
        }
        throw new IllegalStateException("Benchmark polling worker exceeded 4 hours");
    }
}
