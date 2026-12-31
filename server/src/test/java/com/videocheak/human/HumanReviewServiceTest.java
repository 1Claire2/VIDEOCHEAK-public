package com.videocheak.human;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.agent.AgentReviewService;
import com.videocheak.analysis.AnalysisService;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import com.videocheak.review.ReviewEventMapper;
import com.videocheak.review.ReviewStageMapper;
import com.videocheak.review.ReviewTaskMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class HumanReviewServiceTest {
    private final HumanReviewMapper mapper = mock(HumanReviewMapper.class);
    private final ReviewEventMapper events = mock(ReviewEventMapper.class);
    private final VideoMapper videos = mock(VideoMapper.class);
    private final HumanReviewService service = new HumanReviewService(
            mapper, mock(ReviewTaskMapper.class),
            mock(ReviewStageMapper.class), events, videos,
            mock(MediaStorage.class), mock(AnalysisService.class),
            mock(AgentReviewService.class), new ObjectMapper());
    private final String requestId = UUID.randomUUID().toString();
    private final HumanCaseRow reviewCase = new HumanCaseRow();
    private final HumanAssignmentRow assignment = new HumanAssignmentRow();
    private final VideoRow video = new VideoRow();

    @BeforeEach
    void setup() {
        reviewCase.id = 7L;
        reviewCase.taskId = 8L;
        reviewCase.videoId = 9L;
        reviewCase.videoVersion = 1;
        reviewCase.status = "INITIAL_IN_PROGRESS";
        assignment.id = 10L;
        assignment.caseId = 7L;
        assignment.slot = 3;
        assignment.reviewerId = 103L;
        assignment.status = "CLAIMED";
        assignment.version = 2;
        assignment.leaseUntil = Instant.now().plusSeconds(600);
        video.id = 9L;
        video.version = 1;
        video.status = "PENDING_REVIEW";
        video.durationMs = 100000L;
        when(mapper.assignment(10L)).thenReturn(assignment);
        when(mapper.lockAssignment(10L)).thenReturn(assignment);
        when(mapper.lockCase(7L)).thenReturn(reviewCase);
        when(videos.selectById(9L)).thenReturn(video);
        when(mapper.submitSlot(10L, 103L, 2)).thenReturn(1);
        when(mapper.beginRequest(eq(103L), eq(requestId),
                any(), any())).thenAnswer(call -> {
            HumanRequestRow row = new HumanRequestRow();
            row.operation = call.getArgument(2);
            row.payloadHash = call.getArgument(3);
            when(mapper.request(103L, requestId)).thenReturn(row);
            return 1;
        });
        when(mapper.addVote(any())).thenAnswer(call -> {
            HumanVoteRow vote = call.getArgument(0);
            vote.id = 30L;
            return 1;
        });
        when(mapper.byId(7L)).thenReturn(reviewCase);
    }

    @Test
    void thirdUnanimousPassPublishesInFinalization() {
        when(mapper.votesForDecision(7L)).thenReturn(List.of(
                vote(1, "PASS"), vote(2, "PASS"),
                vote(3, "PASS")));
        when(videos.finalizeReview(9L, 1, "PUBLISHED"))
                .thenReturn(1);
        when(mapper.addDecision(any())).thenAnswer(call -> {
            HumanDecisionRow decision = call.getArgument(0);
            decision.id = 41L;
            return 1;
        });
        when(mapper.finishCase(7L, "INITIAL_IN_PROGRESS",
                "PUBLISHED", 41L)).thenAnswer(call -> {
            reviewCase.status = "PUBLISHED";
            return 1;
        });

        Map<String, Object> result = service.submit(
                10L, 103L, submission("PASS"));

        assertEquals("PUBLISHED", result.get("videoStatus"));
        verify(videos).finalizeReview(9L, 1, "PUBLISHED");
        verify(events).add("REVIEW_FINALIZED:41",
                "REVIEW_FINALIZED", 9L, 8L, 0, 0);
        verify(mapper, never()).addSlot(anyLong(), eq(4));
    }

    @Test
    void mixedInitialVotesCreateFourthSeatWithoutPublishing() {
        when(mapper.votesForDecision(7L)).thenReturn(List.of(
                vote(1, "PASS"), vote(2, "REJECT"),
                vote(3, "PASS")));
        when(mapper.changeStatus(7L, "INITIAL_IN_PROGRESS",
                "ARBITRATION_PENDING")).thenAnswer(call -> {
            reviewCase.status = "ARBITRATION_PENDING";
            return 1;
        });

        Map<String, Object> result = service.submit(
                10L, 103L, submission("PASS"));

        assertEquals("ARBITRATION_PENDING", result.get("caseStatus"));
        verify(mapper).addSlot(7L, 4);
        verify(videos, never()).finalizeReview(anyLong(), any(Integer.class),
                any());
    }

    @Test
    void fourthReviewerRejectionIsFinalDecision() {
        reviewCase.status = "ARBITRATION_IN_PROGRESS";
        assignment.slot = 4;
        HumanVoteRow fourth = vote(4, "REJECT");
        fourth.reasonCode = "OTHER";
        when(mapper.votesForDecision(7L)).thenReturn(List.of(
                vote(1, "PASS"), vote(2, "REJECT"),
                vote(3, "PASS"), fourth));
        when(videos.finalizeReview(9L, 1, "REJECTED"))
                .thenReturn(1);
        when(mapper.addDecision(any())).thenAnswer(call -> {
            HumanDecisionRow decision = call.getArgument(0);
            assertEquals("ARBITRATOR", decision.decidedBy);
            decision.id = 42L;
            return 1;
        });
        when(mapper.finishCase(7L, "ARBITRATION_IN_PROGRESS",
                "REJECTED", 42L)).thenAnswer(call -> {
            reviewCase.status = "REJECTED";
            return 1;
        });
        var input = new HumanReviewService.Submission(requestId, 2, 1,
                "REJECT", List.of("SEXUAL_CONTENT", "VIOLENCE_POLITICS",
                        "AD_DIVERSION", "BAD_VISUAL"), "OTHER", "人工确认违规",
                List.of(new HumanReviewService.EvidenceInput(
                        1000L, 2000L, "AD_DIVERSION", "画面证据", null)));

        Map<String, Object> result = service.submit(10L, 103L, input);

        assertEquals("REJECTED", result.get("videoStatus"));
        verify(videos).finalizeReview(9L, 1, "REJECTED");
        verify(events).add("REVIEW_FINALIZED:42",
                "REVIEW_FINALIZED", 9L, 8L, 0, 0);
    }

    private HumanReviewService.Submission submission(String decision) {
        return new HumanReviewService.Submission(requestId, 2, 1,
                decision, List.of("SEXUAL_CONTENT", "VIOLENCE_POLITICS",
                        "AD_DIVERSION", "BAD_VISUAL"),
                null, null, List.of());
    }

    private HumanVoteRow vote(int slot, String decision) {
        HumanVoteRow row = new HumanVoteRow();
        row.id = (long) (20 + slot);
        row.slot = slot;
        row.decision = decision;
        return row;
    }
}
