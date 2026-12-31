package com.videocheak.analysis;

import java.time.Instant;

final class AnalysisTaskRow {
    public Long id;
    public Long taskId;
    public Long videoId;
    public Integer videoVersion;
    public Integer generation;
    public Integer executionAttempt;
    public String analysisVersion;
    public String status;
    public Integer candidateCount;
    public String coverageStatus;
    public String contextStatus;
    public String failureCode;
    public Instant createdAt;
    public Instant startedAt;
    public Instant completedAt;
}

final class EvidenceRow {
    public Long id;
    public Long analysisTaskId;
    public String source;
    public Long startMs;
    public Long endMs;
    public String rawText;
    public String normalizedText;
    public Double boxX;
    public Double boxY;
    public Double boxWidth;
    public Double boxHeight;
    public String objectKey;
    public Double recognitionConfidence;
    public String modelVersion;
}

final class CandidateRow {
    public Long id;
    public Long analysisTaskId;
    public String types;
    public Long startMs;
    public Long endMs;
    public Integer occurrences;
    public Long contextStartMs;
    public Long contextEndMs;
}

final class CoverageRow {
    public Long analysisTaskId;
    public Long startMs;
    public Long endMs;
    public String visualStatus;
    public String audioStatus;
    public String codeStatus;
    public String failureCode;
}

final class ContextRow {
    public Long id;
    public Long analysisTaskId;
    public String source;
    public Long startMs;
    public Long endMs;
    public String rawText;
    public String normalizedText;
    public Double boxX;
    public Double boxY;
    public Double boxWidth;
    public Double boxHeight;
    public Double recognitionConfidence;
    public String modelVersion;
}
