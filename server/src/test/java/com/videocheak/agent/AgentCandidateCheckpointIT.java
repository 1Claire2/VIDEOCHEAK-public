package com.videocheak.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

/** Verify the real MySQL checkpoint columns and SQL; transaction rolls back. */
@SpringBootTest(properties = {
    "spring.rabbitmq.listener.simple.auto-startup=false"
})
class AgentCandidateCheckpointIT {
    @Autowired AgentReviewMapper mapper;

    @Test
    @Transactional
    void persistsProgressAndConfigurationAcrossRestart() {
        AgentReviewRow review = new AgentReviewRow();
        review.taskId = -1_000_001L;
        review.videoId = -1_000_001L;
        review.videoVersion = 0;
        review.analysisTaskId = -1_000_001L;
        review.analysisVersion = "test";
        review.ruleVersion = "v1";
        review.agentVersion = "v2";
        review.modelVersion = "test-model";
        review.generation = 1;
        review.executionAttempt = 1;
        review.coverageStatus = "COMPLETE";
        review.candidateLimit = 300;
        review.batchSize = 10;
        assertEquals(1, mapper.create(review));

        AgentAssessmentRow assessment = new AgentAssessmentRow();
        assessment.agentReviewId = review.id;
        assessment.candidateId = -1_000_001L;
        assessment.startMs = 0L;
        assessment.endMs = 1_000L;
        assessment.contextStartMs = 0L;
        assessment.contextEndMs = 1_000L;
        assessment.recommendation = "ALLOW";
        assessment.ruleIds = "[]";
        assessment.evidenceIds = "[]";
        assessment.counterEvidenceIds = "[]";
        assessment.unresolvedQuestions = "[]";
        assessment.coverageLimitations = "[]";
        assessment.reason = "test";
        assertEquals(1, mapper.addAssessment(assessment));
        assertEquals(1, mapper.updateProgress(review.id, 1, 1, 1));
        assertEquals(1, mapper.byId(review.id).assessmentCount);

        review.generation = 2;
        review.executionAttempt = 2;
        assertEquals(1, mapper.restart(review));
        assertEquals(1, mapper.assessmentCount(review.id, null));
        assertEquals(1, mapper.updateProgress(review.id, 2, 2, 1));
        AgentReviewRow persisted = mapper.byId(review.id);
        assertEquals(1, persisted.assessmentCount);
        assertEquals(300, persisted.candidateLimit);
        assertEquals(10, persisted.batchSize);
    }
}
