ALTER TABLE analysis_tasks
    ADD COLUMN context_status VARCHAR(24) NOT NULL DEFAULT 'NOT_AVAILABLE';

CREATE TABLE analysis_context (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    analysis_task_id BIGINT NOT NULL,
    source VARCHAR(16) NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    raw_text TEXT NOT NULL,
    normalized_text TEXT NOT NULL,
    box_x DOUBLE,
    box_y DOUBLE,
    box_width DOUBLE,
    box_height DOUBLE,
    recognition_confidence DOUBLE,
    model_version VARCHAR(64) NOT NULL,
    KEY idx_context_task_time (analysis_task_id, start_ms, id)
);
