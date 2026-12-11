-- Writing to a server's mods is off until an administrator allows it; agent_capabilities is what its agent reports.
ALTER TABLE minecraft_servers
  ADD COLUMN updates_allowed BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN agent_capabilities VARCHAR(100) NULL;

-- Approved update plans. The payload is never changed after it is written.
CREATE TABLE mod_update_plan (
  id CHAR(36) NOT NULL,
  server_id CHAR(36) NOT NULL,
  actor VARCHAR(100) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  expires_at TIMESTAMP(6) NOT NULL,
  payload LONGTEXT NOT NULL,
  PRIMARY KEY(id),
  FOREIGN KEY(server_id) REFERENCES minecraft_servers(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Jobs the assigned agent executes. active_server holds the server id while the job is unfinished and NULL afterwards,
-- so the unique key allows only one unfinished job per server.
CREATE TABLE mod_update_job (
  id CHAR(36) NOT NULL,
  server_id CHAR(36) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  plan_id CHAR(36) NOT NULL,
  source_job_id CHAR(36) NULL,
  agent_id CHAR(36) NOT NULL,
  generation BIGINT NOT NULL,
  actor VARCHAR(100) NOT NULL,
  idempotency_key VARCHAR(64) NOT NULL,
  state VARCHAR(32) NOT NULL,
  fence BIGINT NOT NULL DEFAULT 0,
  lease_until TIMESTAMP(6) NULL,
  report TEXT NULL,
  scan_id CHAR(36) NULL,
  created_at TIMESTAMP(6) NOT NULL,
  started_at TIMESTAMP(6) NULL,
  completed_at TIMESTAMP(6) NULL,
  active_server CHAR(36) NULL,
  PRIMARY KEY(id),
  UNIQUE KEY mod_update_job_key(idempotency_key),
  UNIQUE KEY mod_update_job_active(active_server),
  INDEX mod_update_job_server(server_id, created_at),
  INDEX mod_update_job_agent(agent_id),
  FOREIGN KEY(server_id) REFERENCES minecraft_servers(id),
  FOREIGN KEY(plan_id) REFERENCES mod_update_plan(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
