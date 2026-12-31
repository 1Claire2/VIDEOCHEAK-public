CREATE TABLE human_review_cases (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id BIGINT NOT NULL,
    video_id BIGINT NOT NULL,
    video_version INT NOT NULL,
    review_round INT NOT NULL,
    rule_version VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL,
    paused_from_status VARCHAR(32),
    version INT NOT NULL DEFAULT 0,
    decision_id BIGINT,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    updated_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    UNIQUE KEY uk_human_case_video_round (video_id, video_version, review_round),
    UNIQUE KEY uk_human_case_task (task_id),
    KEY idx_human_case_queue (status, created_at)
);

CREATE TABLE human_review_assignments (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    case_id BIGINT NOT NULL,
    slot INT NOT NULL,
    reviewer_id BIGINT,
    status VARCHAR(24) NOT NULL DEFAULT 'AVAILABLE',
    version INT NOT NULL DEFAULT 0,
    claimed_at DATETIME(3),
    lease_until DATETIME(3),
    submitted_at DATETIME(3),
    UNIQUE KEY uk_human_assignment_slot (case_id, slot),
    KEY idx_human_assignment_reviewer (reviewer_id, status, lease_until)
);

CREATE TABLE human_review_votes (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    case_id BIGINT NOT NULL,
    assignment_id BIGINT NOT NULL,
    slot INT NOT NULL,
    reviewer_id BIGINT NOT NULL,
    decision VARCHAR(12) NOT NULL,
    checked_categories JSON NOT NULL,
    reason_code VARCHAR(32),
    reason VARCHAR(500),
    evidence JSON NOT NULL,
    submitted_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    UNIQUE KEY uk_human_vote_slot (case_id, slot),
    UNIQUE KEY uk_human_vote_reviewer (case_id, reviewer_id),
    UNIQUE KEY uk_human_vote_assignment (assignment_id)
);

CREATE TABLE human_review_decisions (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    case_id BIGINT NOT NULL,
    video_id BIGINT NOT NULL,
    video_version INT NOT NULL,
    decision VARCHAR(12) NOT NULL,
    decided_by VARCHAR(16) NOT NULL,
    vote_ids JSON NOT NULL,
    public_reason_code VARCHAR(32),
    public_reason VARCHAR(500),
    decided_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    published_at DATETIME(3),
    UNIQUE KEY uk_human_decision_case (case_id),
    KEY idx_human_decision_video (video_id, video_version)
);

CREATE TABLE human_review_actions (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    case_id BIGINT NOT NULL,
    assignment_id BIGINT,
    actor_id BIGINT,
    action VARCHAR(32) NOT NULL,
    occurred_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    KEY idx_human_action_case (case_id, occurred_at)
);

CREATE TABLE human_review_requests (
    actor_id BIGINT NOT NULL,
    request_id CHAR(36) NOT NULL,
    operation VARCHAR(48) NOT NULL,
    payload_hash CHAR(64) NOT NULL,
    response_json JSON,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    PRIMARY KEY (actor_id, request_id)
);

CREATE TABLE human_review_notifications (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    decision_id BIGINT NOT NULL,
    owner_id BIGINT NOT NULL,
    video_id BIGINT NOT NULL,
    decision VARCHAR(12) NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    UNIQUE KEY uk_human_notification_decision (decision_id),
    KEY idx_human_notification_owner (owner_id, id)
);

CREATE TABLE human_review_faults (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    case_id BIGINT NOT NULL,
    assignment_id BIGINT NOT NULL,
    reporter_id BIGINT NOT NULL,
    reason VARCHAR(32) NOT NULL,
    description VARCHAR(500) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    resolved_at DATETIME(3),
    resolved_by BIGINT,
    resolution VARCHAR(500),
    KEY idx_human_fault_status (status, created_at)
);
