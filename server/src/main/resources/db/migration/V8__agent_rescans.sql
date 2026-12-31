CREATE TABLE agent_rescans (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    agent_review_id BIGINT NOT NULL,
    candidate_id BIGINT NOT NULL,
    generation INT NOT NULL,
    execution_attempt INT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    reason VARCHAR(300) NOT NULL,
    coverage_json JSON NOT NULL,
    context_json JSON NOT NULL,
    hits_json JSON NOT NULL,
    snapshot_keys_json JSON NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT (UTC_TIMESTAMP(3)),
    KEY idx_agent_rescan_review (agent_review_id, generation, execution_attempt)
);
