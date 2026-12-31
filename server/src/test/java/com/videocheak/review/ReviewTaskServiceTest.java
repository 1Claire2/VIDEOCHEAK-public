package com.videocheak.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.videocheak.media.MediaProbe;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import org.junit.jupiter.api.Test;

class ReviewTaskServiceTest {
    private final ReviewTaskMapper tasks = mock(ReviewTaskMapper.class);
    private final ReviewStageMapper stages = mock(ReviewStageMapper.class);
    private final ReviewEventMapper events = mock(ReviewEventMapper.class);
    private final ReviewActionMapper actions = mock(ReviewActionMapper.class);
    private final VideoMapper videos = mock(VideoMapper.class);
    private final ReviewTaskService service = new ReviewTaskService(
            tasks, stages, events, actions, videos,
            mock(MediaStorage.class), mock(MediaProbe.class), "v1", 3, 300);

    @Test
    void readyEventCreatesOneTaskAndRunEvent() {
        VideoRow video = new VideoRow();
        video.id = 42L;
        video.version = 0;
        video.status = "PENDING_REVIEW";
        when(videos.selectById(42L)).thenReturn(video);
        doAnswer(invocation -> {
            ReviewTaskRow inserted = invocation.getArgument(0);
            inserted.id = 91L;
            assertEquals(3, inserted.maxAttempts);
            return 1;
        }).when(tasks).insert(any(ReviewTaskRow.class));

        service.onVideoReady(42L);
        verify(stages).add(91L);
        verify(events).add("TASK_RUN:91:0:0", "TASK_RUN", 42L, 91L, 0, 0);

        when(tasks.byVideo(42L)).thenReturn(new ReviewTaskRow());
        service.onVideoReady(42L);
        verify(tasks, times(1)).insert(any(ReviewTaskRow.class));
    }

    @Test
    void mediaSuccessSchedulesEvidenceStage() {
        ReviewTaskRow running = new ReviewTaskRow();
        running.id = 91L;
        running.videoId = 42L;
        running.currentStage = "MEDIA_CHECK";
        running.executionToken = "token";
        when(tasks.byId(91L)).thenReturn(running);
        when(tasks.advanceToEvidence(91L, "token")).thenReturn(1);

        ReviewTaskRow queued = new ReviewTaskRow();
        queued.id = 91L;
        queued.videoId = 42L;
        queued.generation = 1;
        queued.attempts = 0;
        when(tasks.byId(91L)).thenReturn(running, queued);

        service.succeed(91L, "token");

        verify(stages).finish(91L, "MEDIA_CHECK", "SUCCEEDED", null);
        verify(events).add("TASK_RUN:91:1:0", "TASK_RUN", 42L, 91L, 1, 0);
        verify(tasks, never()).succeed(91L, "token");
    }
}
