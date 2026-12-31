CREATE TABLE sys_user (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 username VARCHAR(32) NOT NULL UNIQUE,
 display_name VARCHAR(160) NOT NULL,
 password_hash VARCHAR(255) NOT NULL,
 role VARCHAR(16) NOT NULL,
 status VARCHAR(16) NOT NULL,
 must_change_password BOOLEAN NOT NULL,
 auth_version BIGINT NOT NULL DEFAULT 0,
 version INT NOT NULL DEFAULT 0,
 created_at DATETIME(3) NOT NULL,
 updated_at DATETIME(3) NOT NULL,
 last_login_at DATETIME(3) NULL,
 CONSTRAINT chk_role CHECK (role IN ('UPLOADER','REVIEWER','ADMIN')),
 CONSTRAINT chk_status CHECK (status IN ('ACTIVE','DISABLED')),
 INDEX idx_user_created (created_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE password_reset_ticket (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 user_id BIGINT NOT NULL,
 token_hash BINARY(32) NOT NULL UNIQUE,
 issued_by BIGINT NOT NULL,
 created_at DATETIME(3) NOT NULL,
 expires_at DATETIME(3) NOT NULL,
 consumed_at DATETIME(3) NULL,
 revoked_at DATETIME(3) NULL,
 FOREIGN KEY (user_id) REFERENCES sys_user(id),
 FOREIGN KEY (issued_by) REFERENCES sys_user(id),
 INDEX idx_reset_user (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE security_audit_log (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 actor_user_id BIGINT NULL,
 target_user_id BIGINT NULL,
 action VARCHAR(40) NOT NULL,
 result VARCHAR(16) NOT NULL,
 reason_code VARCHAR(64) NULL,
 change_reason VARCHAR(200) NULL,
 changes_json JSON NOT NULL,
 request_id VARCHAR(36) NOT NULL,
 occurred_at DATETIME(3) NOT NULL,
 INDEX idx_audit_time (occurred_at, id),
 INDEX idx_audit_actor (actor_user_id, occurred_at),
 INDEX idx_audit_target (target_user_id, occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE session_revocation_event (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 user_id BIGINT NOT NULL,
 new_auth_version BIGINT NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 attempts INT NOT NULL DEFAULT 0,
 next_retry_at DATETIME(3) NOT NULL,
 created_at DATETIME(3) NOT NULL,
 completed_at DATETIME(3) NULL,
 FOREIGN KEY (user_id) REFERENCES sys_user(id),
 INDEX idx_revocation_pending (status, next_retry_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
