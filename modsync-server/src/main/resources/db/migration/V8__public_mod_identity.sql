-- Public artifacts this control plane has published after Modrinth verified them: one row per server and exact hash.
-- artifact is the Modrinth metadata without any server's classification; classification is what that server published.
CREATE TABLE public_mod_identity (
  sha512 CHAR(128) NOT NULL,
  server_id CHAR(36) NOT NULL,
  project_id VARCHAR(128) NOT NULL,
  version_id VARCHAR(128) NOT NULL,
  classification VARCHAR(30) NOT NULL,
  provenance VARCHAR(1000) NOT NULL,
  artifact LONGTEXT NOT NULL,
  verified_at TIMESTAMP(6) NOT NULL,
  PRIMARY KEY(sha512, server_id),
  INDEX public_mod_identity_project(project_id),
  FOREIGN KEY(server_id) REFERENCES minecraft_servers(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Shadow notes live apart from detail, so they never take room from the review list.
ALTER TABLE publication_history ADD COLUMN shadow MEDIUMTEXT NULL;
