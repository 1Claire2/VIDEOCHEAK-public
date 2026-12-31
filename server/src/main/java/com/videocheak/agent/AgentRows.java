package com.videocheak.agent;

import java.time.Instant;

final class AgentReviewRow {
    public Long id;
    public Long taskId;
    public Long videoId;
    public Integer videoVersion;
    public Long analysisTaskId;
    public String analysisVersion;
    public String ruleVersion;
    public String agentVersion;
    public String modelVersion;
    public Integer generation;
    public Integer executionAttempt;
    public String status;
    public String recommendation;
    public Integer assessmentCount;
    public Integer candidateLimit;
    public Integer batchSize;
    public String coverageStatus;
    public String failureCode;
    public String reason;
    public String unresolvedQuestions;
    public String unprocessedRanges;
    public Instant createdAt;
    public Instant startedAt;
    public Instant completedAt;
}

final class AgentAssessmentRow {
    public Long id;
    public Long agentReviewId;
    public Long candidateId;
    public Long startMs;
    public Long endMs;
    public Long contextStartMs;
    public Long contextEndMs;
    public String recommendation;
    public String ruleIds;
    public String evidenceIds;
    public String counterEvidenceIds;
    public String unresolvedQuestions;
    public String coverageLimitations;
    public String reason;
    public String exceptionConsidered;
}

final class AgentTraceRow {
    public Long id;
    public Long agentReviewId;
    public Integer step;
    public String kind;
    public String toolName;
    public Long durationMs;
    public Integer inputTokens;
    public Integer outputTokens;
    public String status;
    public String errorCode;
    public Instant createdAt;
}

final class AgentRescanRow {
    public Long id;
    public Long agentReviewId;
    public Long candidateId;
    public Integer generation;
    public Integer executionAttempt;
    public Long startMs;
    public Long endMs;
    public String reason;
    public String coverageJson;
    public String contextJson;
    public String hitsJson;
    public String snapshotKeysJson;
}
