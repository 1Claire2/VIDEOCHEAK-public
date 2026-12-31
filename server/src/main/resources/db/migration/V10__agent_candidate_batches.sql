ALTER TABLE agent_reviews
    ADD COLUMN candidate_limit INT NOT NULL DEFAULT 30,
    ADD COLUMN batch_size INT NOT NULL DEFAULT 100;
