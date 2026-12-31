package com.videocheak.media;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;

@Component
public class MediaWorker {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(MediaWorker.class);
    private final UploadMapper uploads;
    private final VideoMapper videos;
    private final MediaStorage storage;
    private final MediaProbe probe;
    private final MediaService service;
    private final int failedRetentionHours;

    public MediaWorker(UploadMapper uploads, VideoMapper videos,
                       MediaStorage storage, MediaProbe probe,
                       MediaService service,
                       @Value("${app.media.failed-original-retention-hours:24}")
                       int failedRetentionHours) {
        if (failedRetentionHours < 1 || failedRetentionHours > 168) {
            throw new IllegalArgumentException(
                    "Failed original retention must be 1-168 hours");
        }
        this.uploads = uploads;
        this.videos = videos;
        this.storage = storage;
        this.probe = probe;
        this.service = service;
        this.failedRetentionHours = failedRetentionHours;
    }
    @Scheduled(fixedDelay = 10000)
    public void run() {
        for (UploadRow row : uploads.expired()) {
            uploads.expire(row.id);
        }
        for (UploadRow candidate : uploads.due()) {
            processUpload(candidate.id);
        }
        for (VideoRow video : videos.deleting()) {
            try {
                storage.delete(video.objectKey);
                videos.markDeleted(video.id);
            } catch (Exception error) {
                log.warn("Media delete deferred video={}", video.id, error);
            }
        }
    }

    void processUpload(String uploadId) {
        UploadRow candidate = uploads.byId(uploadId);
        if (candidate == null || !List.of("COMPLETING", "VERIFYING",
                "CANCELLING").contains(candidate.status)) {
            return;
        }
        if (uploads.claim(candidate.id, candidate.status,
                Instant.now().plus(Duration.ofMinutes(5))) != 1) {
            return;
        }
        UploadRow row = uploads.byId(candidate.id);
        try {
            switch (row.status) {
                case "COMPLETING" -> complete(row);
                case "VERIFYING" -> verify(row);
                case "CANCELLING" -> cancel(row);
                default -> throw new IllegalStateException(
                        "Unexpected media state " + row.status);
            }
        } catch (MediaProbe.TooLongException invalid) {
            fail(row, "MEDIA_TOO_LONG");
        } catch (MediaProbe.InvalidMediaException invalid) {
            fail(row, "MEDIA_INVALID");
        } catch (Exception error) {
            log.warn("Media task deferred upload={} state={}",
                    row.id, row.status, error);
            String reason = error instanceof IOException
                    ? "MEDIA_PROCESSOR_UNAVAILABLE"
                    : error instanceof SdkException
                    ? "OBJECT_STORAGE_UNAVAILABLE"
                    : "DEPENDENCY_UNAVAILABLE";
            uploads.retryAt(row.id, row.status,
                    Instant.now().plus(Duration.ofMinutes(2)), reason);
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void fail(UploadRow row, String reason) {
        uploads.failWithCleanup(row.id, row.status, reason,
                Instant.now().plus(Duration.ofHours(failedRetentionHours)));
    }
    private void complete(UploadRow row) {
        if (!storage.exists(row.objectKey)) {
            List<MediaStorage.Part> parts = storage.parts(
                    row.objectKey, row.storageUploadId);
            service.validateParts(row, parts);
            storage.complete(row.objectKey, row.storageUploadId, parts);
        }
        if (storage.size(row.objectKey) != row.sizeBytes) {
            fail(row, "MEDIA_INVALID");
            return;
        }
        uploads.move(row.id, "COMPLETING", "VERIFYING", null);
    }

    private void verify(UploadRow row) throws IOException, InterruptedException {
        if (storage.size(row.objectKey) != row.sizeBytes) {
            throw new MediaProbe.InvalidMediaException();
        }
        MediaProbe.Metadata metadata = probe.probe(storage.readUrl(row.objectKey));
        service.ready(row, metadata);
    }

    private void cancel(UploadRow row) {
        if (row.storageUploadId != null) {
            try {
                storage.abort(row.objectKey, row.storageUploadId);
            } catch (NoSuchUploadException ignored) {
                // The multipart may already have been removed.
            }
        }
        uploads.finishState(row.id, "CANCELLING",
                "UPLOAD_EXPIRED".equals(row.failureCode)
                        ? "EXPIRED" : "CANCELLED", row.failureCode);
    }
    @Scheduled(fixedDelay = 60000)
    public void cleanFailedOriginals() {
        for (UploadRow candidate : uploads.cleanupDue()) {
            cleanFailedOriginal(candidate.id);
        }
    }

    void cleanFailedOriginal(String uploadId) {
        String token = UUID.randomUUID().toString();
        if (uploads.claimCleanup(uploadId,
                Instant.now().plus(Duration.ofMinutes(5)), token) != 1) {
            return;
        }
        UploadRow row = uploads.byId(uploadId);
        try {
            if (storage.exists(row.objectKey)) {
                storage.delete(row.objectKey);
            }
            if (row.storageUploadId != null) {
                try {
                    storage.abort(row.objectKey, row.storageUploadId);
                } catch (NoSuchUploadException ignored) {
                    // A completed upload has no multipart session to abort.
                }
            }
            if (storage.exists(row.objectKey)) {
                throw new IllegalStateException("Failed original still exists");
            }
            uploads.finishCleanup(row.id, token);
        } catch (Exception error) {
            int attempts = row.cleanupAttempts == null
                    ? 1 : row.cleanupAttempts;
            long minutes = Math.min(30L,
                    1L << Math.min(attempts, 5));
            String reason = error instanceof SdkException
                    ? "OBJECT_STORAGE_UNAVAILABLE"
                    : "DEPENDENCY_UNAVAILABLE";
            uploads.retryCleanup(row.id, token,
                    Instant.now().plus(Duration.ofMinutes(minutes)), reason);
            log.warn("Failed original cleanup deferred upload={} code={}",
                    row.id, reason);
        }
    }

    @Scheduled(initialDelay=3600000,fixedDelay=3600000)
    public void cleanOrphanedMultipartUploads(){
        try {
            for(var upload:storage.staleMultipartUploads(Instant.now().minus(Duration.ofHours(1)))){
                var row=uploads.byObjectKey(upload.key());
                if(row!=null&&!java.util.List.of("CANCELLED","EXPIRED","FAILED","READY").contains(row.status))continue;
                try{storage.abort(upload.key(),upload.uploadId());}
                catch(software.amazon.awssdk.services.s3.model.NoSuchUploadException ignored){}
            }
        }catch(Exception e){log.warn("Orphaned multipart cleanup deferred",e);}
    }
}
