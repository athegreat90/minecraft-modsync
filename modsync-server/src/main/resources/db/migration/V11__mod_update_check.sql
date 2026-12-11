-- The latest mod update check of each server. It is a cache: scan_id says which inventory it describes, and a different
-- accepted snapshot makes it stale.
CREATE TABLE mod_update_check (
  server_id CHAR(36) NOT NULL,
  scan_id CHAR(36) NOT NULL,
  checked_at TIMESTAMP(6) NOT NULL,
  payload LONGTEXT NOT NULL,
  PRIMARY KEY(server_id),
  FOREIGN KEY(server_id) REFERENCES minecraft_servers(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
