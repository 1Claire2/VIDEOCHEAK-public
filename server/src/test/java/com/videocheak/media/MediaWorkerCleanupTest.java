package com.videocheak.media;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.exception.SdkClientException;

class MediaWorkerCleanupTest {
    private final UploadMapper uploads = mock(UploadMapper.class);
    private final VideoMapper videos = mock(VideoMapper.class);
    private final MediaStorage storage = mock(MediaStorage.class);
    private final MediaProbe probe = mock(MediaProbe.class);
    private final MediaService service = mock(MediaService.class);
    private final MediaWorker worker = new MediaWorker(
            uploads, videos, storage, probe, service, 24);

    @Test
    void invalidMediaSchedulesCleanupAfterRetention() throws Exception {
        UploadRow row = new UploadRow();
        row.id = "failed-test";
        row.status = "VERIFYING";
        row.objectKey = "original/test/failed-test";
        row.sizeBytes = 10L;
        when(uploads.due()).thenReturn(List.of(row));
        when(uploads.claim(eq(row.id), eq("VERIFYING"), any()))
                .thenReturn(1);
        when(uploads.byId(row.id)).thenReturn(row);
        when(storage.size(row.objectKey)).thenReturn(10L);
        when(storage.readUrl(row.objectKey)).thenReturn("http://localhost/test");
        when(probe.probe(any())).thenThrow(new MediaProbe.InvalidMediaException());

        Instant before = Instant.now();
        worker.run();
        Instant after = Instant.now();
        ArgumentCaptor<Instant> due = ArgumentCaptor.forClass(Instant.class);
        verify(uploads).failWithCleanup(eq(row.id), eq("VERIFYING"),
                eq("MEDIA_INVALID"), due.capture());
        assertEquals(true, !due.getValue().isBefore(before.plus(Duration.ofHours(24))));
        assertEquals(true, !due.getValue().isAfter(after.plus(Duration.ofHours(24))));
    }

    @Test
    void successfulCleanupDeletesObjectAndMarksCompletion() {
        UploadRow row = failedRow();
        when(uploads.cleanupDue()).thenReturn(List.of(row));
        when(uploads.claimCleanup(eq(row.id), any(), any()))
                .thenReturn(1);
        when(uploads.byId(row.id)).thenReturn(row);
        when(storage.exists(row.objectKey)).thenReturn(true, false);

        worker.cleanFailedOriginals();

        verify(storage).delete(row.objectKey);
        verify(uploads).finishCleanup(eq(row.id), any());
        verify(uploads, never()).retryCleanup(eq(row.id), any(), any(), any());
    }

    @Test
    void storageFailureRetainsCleanupForRetry() {
        UploadRow row = failedRow();
        when(uploads.cleanupDue()).thenReturn(List.of(row));
        when(uploads.claimCleanup(eq(row.id), any(), any()))
                .thenReturn(1);
        when(uploads.byId(row.id)).thenReturn(row);
        when(storage.exists(row.objectKey)).thenThrow(
                SdkClientException.create("offline"));

        Instant before = Instant.now();
        worker.cleanFailedOriginals();
        ArgumentCaptor<Instant> next = ArgumentCaptor.forClass(Instant.class);
        verify(uploads).retryCleanup(eq(row.id), any(), next.capture(),
                eq("OBJECT_STORAGE_UNAVAILABLE"));
        assertEquals(true, !next.getValue().isBefore(
                before.plus(Duration.ofMinutes(2))));
        verify(uploads, never()).finishCleanup(eq(row.id), any());
    }

    private UploadRow failedRow() {
        UploadRow row = new UploadRow();
        row.id = "failed-test";
        row.status = "FAILED";
        row.objectKey = "original/test/failed-test";
        row.cleanupAttempts = 1;
        return row;
    }
}
