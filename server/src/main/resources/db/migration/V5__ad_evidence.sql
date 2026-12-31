INSERT INTO review_task_stages(task_id,name,status)
SELECT id,'AD_EVIDENCE','QUEUED' FROM review_tasks;

-- Continue previously completed media checks in the new evidence stage.
UPDATE review_tasks t JOIN videos v ON v.id=t.video_id
SET t.status='QUEUED', t.current_stage='AD_EVIDENCE', t.attempts=0,
    t.generation=t.generation+1, t.version=t.version+1,
    t.updated_at=UTC_TIMESTAMP(3)
WHERE t.status='SUCCEEDED' AND t.current_stage='MEDIA_CHECK'
  AND v.status='PENDING_REVIEW' AND v.version=t.video_version;

INSERT INTO media_events(event_key,event_type,video_id,task_id,generation,
                         expected_attempts,status,available_at,created_at)
SELECT CONCAT('TASK_RUN:',t.id,':',t.generation,':0'), 'TASK_RUN',
       t.video_id,t.id,t.generation,0,'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3)
FROM review_tasks t
WHERE t.status='QUEUED' AND t.current_stage='AD_EVIDENCE'
  AND NOT EXISTS (SELECT 1 FROM media_events e
                  WHERE e.event_key=CONCAT('TASK_RUN:',t.id,':',t.generation,':0'));

CREATE TABLE analysis_tasks (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id BIGINT NOT NULL,
    video_id BIGINT NOT NULL,
    video_version INT NOT NULL,
    generation INT NOT NULL,
    execution_attempt INT NOT NULL,
    analysis_version VARCHAR(32) NOT NULL,
    status VARCHAR(24) NOT NULL,
    candidate_count INT NOT NULL DEFAULT 0,
    coverage_status VARCHAR(24) NOT NULL DEFAULT 'PARTIAL',
    failure_code VARCHAR(64),
    created_at DATETIME(3) NOT NULL,
    started_at DATETIME(3),
    completed_at DATETIME(3),
    UNIQUE KEY uk_analysis_task (task_id, video_version, analysis_version),
    KEY idx_analysis_video (video_id, id)
);

CREATE TABLE analysis_coverage (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    analysis_task_id BIGINT NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    visual_status VARCHAR(24) NOT NULL,
    audio_status VARCHAR(24) NOT NULL,
    code_status VARCHAR(24) NOT NULL,
    failure_code VARCHAR(64),
    KEY idx_coverage_task (analysis_task_id, start_ms)
);

CREATE TABLE analysis_evidence (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    analysis_task_id BIGINT NOT NULL,
    source VARCHAR(16) NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    raw_text TEXT,
    normalized_text TEXT,
    box_x DOUBLE, box_y DOUBLE, box_width DOUBLE, box_height DOUBLE,
    object_key VARCHAR(512),
    recognition_confidence DOUBLE,
    model_version VARCHAR(64) NOT NULL,
    KEY idx_evidence_task (analysis_task_id, start_ms)
);

CREATE TABLE analysis_candidates (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    analysis_task_id BIGINT NOT NULL,
    types VARCHAR(256) NOT NULL,
    start_ms BIGINT NOT NULL,
    end_ms BIGINT NOT NULL,
    occurrences INT NOT NULL,
    context_start_ms BIGINT NOT NULL,
    context_end_ms BIGINT NOT NULL,
    KEY idx_candidate_task (analysis_task_id, start_ms)
);

CREATE TABLE analysis_candidate_evidence (
    candidate_id BIGINT NOT NULL,
    evidence_id BIGINT NOT NULL,
    PRIMARY KEY (candidate_id, evidence_id)
);
