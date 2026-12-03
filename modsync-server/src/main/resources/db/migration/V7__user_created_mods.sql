-- Mods an administrator declared as their own. identity_key is SHA-256 of the loader plus the sorted mod ids, so a
-- registration survives rebuilds and renames. scope_key is a server UUID or 'global' (a nullable server_id could not be unique).
CREATE TABLE user_created_mods (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  scope_key VARCHAR(36) NOT NULL,
  server_id CHAR(36),
  identity_key CHAR(64) NOT NULL,
  loader VARCHAR(80) NOT NULL,
  display_name VARCHAR(200) NOT NULL,
  source_repository VARCHAR(500),
  classification VARCHAR(30),
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  last_seen_version VARCHAR(100),
  last_seen_sha512 CHAR(128),
  last_seen_at TIMESTAMP(6) NULL,
  notes VARCHAR(1000),
  created_by VARCHAR(100) NOT NULL,
  updated_by VARCHAR(100) NOT NULL,
  created_at TIMESTAMP(6) NOT NULL,
  updated_at TIMESTAMP(6) NOT NULL,
  UNIQUE KEY user_created_identity(scope_key, identity_key),
  FOREIGN KEY(server_id) REFERENCES minecraft_servers(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- One mod id belongs to at most one registration per scope.
CREATE TABLE user_created_mod_ids (
  registration_id BIGINT NOT NULL,
  scope_key VARCHAR(36) NOT NULL,
  mod_id VARCHAR(128) NOT NULL,
  PRIMARY KEY(registration_id, mod_id),
  UNIQUE KEY user_created_mod_id(scope_key, mod_id),
  FOREIGN KEY(registration_id) REFERENCES user_created_mods(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
