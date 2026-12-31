package com.videocheak.human;

import java.time.Instant;

final class HumanCaseRow {
    public Long id;
    public Long taskId;
    public Long videoId;
    public Integer videoVersion;
    public Integer reviewRound;
    public String ruleVersion;
    public String status;
    public String pausedFromStatus;
    public Integer version;
    public Long decisionId;
    public Instant createdAt;
    public Instant updatedAt;
}

final class HumanAssignmentRow {
    public Long id;
    public Long caseId;
    public Integer slot;
    public Long reviewerId;
    public String status;
    public Integer version;
    public Instant claimedAt;
    public Instant leaseUntil;
    public Instant submittedAt;
}

final class HumanVoteRow {
    public Long id;
    public Long caseId;
    public Long assignmentId;
    public Integer slot;
    public Long reviewerId;
    public String decision;
    public String checkedCategories;
    public String reasonCode;
    public String reason;
    public String evidence;
    public Instant submittedAt;
}

final class HumanDecisionRow {
    public Long id;
    public Long caseId;
    public Long videoId;
    public Integer videoVersion;
    public String decision;
    public String decidedBy;
    public String voteIds;
    public String publicReasonCode;
    public String publicReason;
    public Instant decidedAt;
    public Instant publishedAt;
}

final class HumanRequestRow {
    public Long actorId;
    public String requestId;
    public String operation;
    public String payloadHash;
    public String responseJson;
}

final class HumanNotificationRow {
    public Long id;
    public Long decisionId;
    public Long ownerId;
    public Long videoId;
    public String decision;
    public Instant createdAt;
}

final class HumanFaultRow {
    public Long id;
    public Long caseId;
    public Long assignmentId;
    public Long reporterId;
    public String reason;
    public String description;
    public String status;
    public Instant createdAt;
    public Instant resolvedAt;
    public Long resolvedBy;
    public String resolution;
}
