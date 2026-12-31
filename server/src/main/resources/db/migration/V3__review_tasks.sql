ALTER TABLE media_events
    ADD COLUMN task_id BIGINT NULL,
    ADD COLUMN generation INT NULL,
    ADD COLUMN expected_attempts INT NULL,
    ADD COLUMN available_at DATETIME(3) NULL,
    ADD COLUMN lease_until DATETIME(3) NULL,
    ADD COLUMN attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN published_at DATETIME(3) NULL,
    ADD KEY idx_media_event_dispatch (status, available_at, lease_until);

UPDATE media_events SET available_at = created_at WHERE available_at IS NULL;

CREATE TABLE review_tasks (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    video_id BIGINT NOT NULL,
    video_version INT NOT NULL,
    review_round INT NOT NULL,
    rule_version VARCHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL,
    current_stage VARCHAR(64) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL,
    generation INT NOT NULL DEFAULT 0,
    execution_token VARCHAR(36),
    failure_code VARCHAR(64),
    next_run_at DATETIME(3),
    lease_until DATETIME(3),
    version INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_review_video_round (video_id, video_version, review_round),
    KEY idx_review_status (status, next_run_at, lease_until),
    KEY idx_review_video (video_id, id)
);

CREATE TABLE review_task_stages (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id BIGINT NOT NULL,
    name VARCHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    started_at DATETIME(3),
    finished_at DATETIME(3),
    failure_code VARCHAR(64),
    UNIQUE KEY uk_review_stage (task_id, name)
);

CREATE TABLE review_task_actions (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id BIGINT NOT NULL,
    actor_id BIGINT,
    action VARCHAR(32) NOT NULL,
    reason VARCHAR(200),
    occurred_at DATETIME(3) NOT NULL,
    KEY idx_review_action (task_id, occurred_at)
);
