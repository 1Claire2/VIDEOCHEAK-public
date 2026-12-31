package com.videocheak.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videocheak.analysis.AnalysisService;
import com.videocheak.media.MediaStorage;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import com.videocheak.review.ReviewTaskMapper;
import com.videocheak.review.ReviewTaskRow;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class AgentBatchProcessingTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void resumesAtSecondBatchAndFinishesAll31Candidates() throws Exception {
        Harness harness = new Harness(31, 300, 10, true);

        assertThrows(AgentReviewService.AgentFailureException.class,
                () -> harness.service.run(1, "token"));
        assertEquals(10, harness.saved.size());

        harness.task.attempts = 2;
        harness.service.run(1, "token");

        assertEquals(31, harness.saved.size());
        assertEquals("ALLOW", harness.review.get().recommendation);
        assertEquals(31, harness.review.get().assessmentCount);
        assertEquals(1, harness.calls.get(1));
        assertEquals(2, harness.calls.get(11));
        assertEquals(1, harness.calls.get(31));
        verify(harness.mapper, never()).clearAssessments(7);
    }

    @Test
    void budgetExhaustionCannotBecomeAllow() throws Exception {
        Harness harness = new Harness(3, 2, 2, false);

        harness.service.run(1, "token");

        assertEquals(2, harness.saved.size());
        assertEquals("ANALYSIS_INCOMPLETE", harness.review.get().recommendation);
        assertTrue(harness.review.get().unprocessedRanges
                .contains("AGENT_CANDIDATE_BUDGET_EXCEEDED"));
    }

    @Test
    void filteredLastCandidateIsSavedForHumanReview() throws Exception {
        Harness harness = new Harness(31, 300, 10, false, 31);

        harness.service.run(1, "token");

        assertEquals(31, harness.saved.size());
        assertEquals(31, harness.review.get().assessmentCount);
        assertEquals("REVIEW_REQUIRED", harness.review.get().recommendation);
        assertEquals("REVIEW_REQUIRED", harness.saved.get(31L).recommendation);
        assertEquals("[]", harness.saved.get(31L).evidenceIds);
        assertTrue(harness.saved.get(31L).coverageLimitations
                .contains("MODEL_CONTENT_FILTERED"));
    }

    @Test
    void t021ShapeCompletesAfterFifthCandidateIsContentFiltered()
            throws Exception {
        Harness harness = new Harness(5, 300, 10, false, 5);

        harness.service.run(1, "token");

        assertEquals(5, harness.saved.size());
        assertEquals(5, harness.review.get().assessmentCount);
        assertEquals("REVIEW_REQUIRED", harness.review.get().recommendation);
        assertEquals("REVIEW_REQUIRED", harness.saved.get(5L).recommendation);
        assertTrue(harness.saved.get(5L).coverageLimitations
                .contains("MODEL_CONTENT_FILTERED"));
        assertEquals(1, harness.calls.get(5));
    }

    @Test
    void rejectedModelRequestBecomesSavedHumanReview() throws Exception {
        Harness harness = new Harness(1, 300, 10, false, 1,
                "MODEL_REQUEST_REJECTED");

        harness.service.run(1, "token");

        assertEquals(1, harness.saved.size());
        assertEquals("REVIEW_REQUIRED", harness.review.get().recommendation);
        assertEquals("REVIEW_REQUIRED", harness.saved.get(1L).recommendation);
        assertTrue(harness.saved.get(1L).coverageLimitations
                .contains("MODEL_REQUEST_REJECTED"));
    }

    @Test
    void truncatedCandidateDoesNotFailRemainingBatch() throws Exception {
        Harness harness = new Harness(5, 300, 10, false, 2,
                "MODEL_OUTPUT_TRUNCATED");

        harness.service.run(1, "token");

        assertEquals(5, harness.saved.size());
        assertEquals("REVIEW_REQUIRED", harness.review.get().recommendation);
        assertEquals("REVIEW_REQUIRED", harness.saved.get(2L).recommendation);
        assertTrue(harness.saved.get(2L).coverageLimitations
                .contains("MODEL_OUTPUT_TRUNCATED"));
        assertEquals(1, harness.calls.get(2));
        assertEquals(1, harness.calls.get(5));
    }

    @Test
    void malformedModelOutputAlsoBecomesHumanReview() throws Exception {
        Harness harness = new Harness(2, 300, 10, false, 1,
                "MODEL_OUTPUT_INVALID");

        harness.service.run(1, "token");

        assertEquals(2, harness.saved.size());
        assertEquals("REVIEW_REQUIRED", harness.review.get().recommendation);
        assertTrue(harness.saved.get(1L).coverageLimitations
                .contains("MODEL_OUTPUT_INVALID"));
    }

    private final class Harness {
        final AgentReviewMapper mapper = mock(AgentReviewMapper.class);
        final ReviewTaskMapper tasks = mock(ReviewTaskMapper.class);
        final VideoMapper videos = mock(VideoMapper.class);
        final AnalysisService analysis = mock(AnalysisService.class);
        final AgentModelClient model = mock(AgentModelClient.class);
        final MediaStorage storage = mock(MediaStorage.class);
        final Map<Long, AgentAssessmentRow> saved = new LinkedHashMap<>();
        final Map<Integer, Integer> calls = new HashMap<>();
        final AtomicReference<AgentReviewRow> review = new AtomicReference<>();
        final ReviewTaskRow task = new ReviewTaskRow();
        final AgentReviewService service;

        Harness(int total, int maximum, int batchSize, boolean failAt11)
                throws Exception {
            this(total, maximum, batchSize, failAt11, -1);
        }

        Harness(int total, int maximum, int batchSize, boolean failAt11,
                int filteredCandidate)
                throws Exception {
            this(total, maximum, batchSize, failAt11, filteredCandidate,
                    "MODEL_CONTENT_FILTERED");
        }

        Harness(int total, int maximum, int batchSize, boolean failAt11,
                int filteredCandidate, String deterministicFailureCode)
                throws Exception {
            task.id = 1L;
            task.videoId = 2L;
            task.videoVersion = 0;
            task.ruleVersion = "v1";
            task.status = "RUNNING";
            task.currentStage = "AGENT_REVIEW";
            task.executionToken = "token";
            task.generation = 1;
            task.attempts = 1;
            when(tasks.byId(1L)).thenReturn(task);

            VideoRow video = new VideoRow();
            video.id = 2L;
            video.version = 0;
            video.status = "PENDING_REVIEW";
            video.durationMs = total * 1_000L;
            when(videos.selectById(2L)).thenReturn(video);

            when(analysis.analysisId(1L, 0)).thenReturn("99");
            when(analysis.task(99L)).thenReturn(Map.of(
                    "status", "COMPLETED", "analysisVersion", "v1",
                    "contextStatus", "COMPLETE"));
            when(analysis.coverage(99L)).thenReturn(Map.of("status", "COMPLETE"));
            when(analysis.unprocessedRanges(1L, 0, video.durationMs))
                    .thenReturn(List.of());
            when(analysis.candidates(eq(99L), anyInt(), anyInt(), isNull()))
                    .thenAnswer(invocation -> {
                        int page = invocation.getArgument(1);
                        int size = invocation.getArgument(2);
                        List<Map<String, Object>> items = new ArrayList<>();
                        int first = (page - 1) * size + 1;
                        for (int id = first; id <= Math.min(total, first + size - 1);
                                id++) {
                            items.add(Map.of("candidateId", String.valueOf(id)));
                        }
                        return Map.of("total", (long) total, "items", items);
                    });
            when(analysis.candidate(eq(99L), anyLong()))
                    .thenAnswer(invocation -> candidate(invocation.getArgument(1)));
            when(analysis.context(eq(99L), anyLong(), anyLong()))
                    .thenReturn(Map.of("items", List.of(), "status", "AVAILABLE",
                            "truncated", false));

            when(model.modelVersion()).thenReturn("fake-model");
            AtomicBoolean failOnce = new AtomicBoolean(failAt11);
            when(model.assess(anyMap(), anyList(), anyList(), isNull()))
                    .thenAnswer(invocation -> {
                        Map<String, Object> item = invocation.getArgument(0);
                        int id = Integer.parseInt((String) item.get("candidateId"));
                        calls.merge(id, 1, Integer::sum);
                        if (id == filteredCandidate) {
                            throw new AgentReviewService.AgentFailureException(
                                    deterministicFailureCode);
                        }
                        if (id == 11 && failOnce.getAndSet(false)) {
                            throw new AgentReviewService.AgentFailureException(
                                    "MODEL_UNAVAILABLE");
                        }
                        String evidenceId = String.valueOf(1_000 + id);
                        String decision = """
                                {"recommendation":"ALLOW","reason":"场景客观展示",
                                 "ruleIds":["EX_SCENE"],"evidenceIds":["%s"],
                                 "counterEvidenceIds":[],
                                 "exceptionConsidered":"客观场景，无引流号召",
                                 "unresolvedQuestions":[]}
                                """.formatted(evidenceId);
                        return new AgentModelClient.ModelResult(
                                json.readTree(decision), 10, 10);
                    });

            when(mapper.byTask(1L)).thenAnswer(invocation -> review.get());
            when(mapper.create(any())).thenAnswer(invocation -> {
                AgentReviewRow row = invocation.getArgument(0);
                row.id = 7L;
                review.set(row);
                return 1;
            });
            when(mapper.restart(any())).thenReturn(1);
            when(mapper.assessment(eq(7L), anyLong()))
                    .thenAnswer(invocation -> saved.get(invocation.getArgument(1)));
            when(mapper.addAssessment(any())).thenAnswer(invocation -> {
                AgentAssessmentRow row = invocation.getArgument(0);
                saved.put(row.candidateId, row);
                return 1;
            });
            when(mapper.assessmentCount(eq(7L), isNull()))
                    .thenAnswer(invocation -> (long) saved.size());
            when(mapper.allAssessments(7L))
                    .thenAnswer(invocation -> new ArrayList<>(saved.values()));
            when(mapper.updateProgress(eq(7L), anyInt(), anyInt(), anyLong()))
                    .thenReturn(1);
            when(mapper.finish(any())).thenReturn(1);

            PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
            when(manager.getTransaction(any())).thenAnswer(
                    invocation -> new SimpleTransactionStatus());
            TransactionTemplate transactions = new TransactionTemplate(manager);
            service = new AgentReviewService(mapper, tasks, videos, analysis,
                    model, storage, json, transactions, "v1", batchSize,
                    maximum);
        }

        Map<String, Object> candidate(long candidateId) {
            String evidenceId = String.valueOf(1_000 + candidateId);
            long start = (candidateId - 1) * 1_000;
            return Map.of(
                    "candidateId", String.valueOf(candidateId),
                    "startMs", start, "endMs", start + 500,
                    "contextStartMs", start, "contextEndMs", start + 1_000,
                    "evidenceIds", List.of(evidenceId),
                    "evidence", List.of(Map.of(
                            "evidenceId", evidenceId,
                            "artifactAvailable", false)));
        }
    }
}
