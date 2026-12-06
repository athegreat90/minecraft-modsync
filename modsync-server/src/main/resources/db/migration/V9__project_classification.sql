-- What a server decided about a whole Modrinth project, so a new version of a classified project needs no new approval.
-- origin is ADMIN (an administrator approved a file of the project) or MANIFEST (inherited from a published manifest).
CREATE TABLE project_classification (
  server_id CHAR(36) NOT NULL,
  project_id VARCHAR(128) NOT NULL,
  classification VARCHAR(30) NOT NULL,
  origin VARCHAR(16) NOT NULL,
  detail VARCHAR(500) NULL,
  updated_at TIMESTAMP(6) NOT NULL,
  PRIMARY KEY(server_id, project_id),
  INDEX project_classification_project(project_id),
  FOREIGN KEY(server_id) REFERENCES minecraft_servers(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Who decided an exact-hash approval: every earlier row defaults to ADMIN, then the rows the automatic publisher
-- and the user-created registry wrote are recognised by the reason they carry. Nothing is deleted or rewritten.
ALTER TABLE classification_overrides ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'ADMIN';
UPDATE classification_overrides SET source = 'AUTO' WHERE reason LIKE 'Automatically %';
UPDATE classification_overrides SET source = 'USER_CREATED' WHERE reason LIKE 'User-created registration%';

-- Backfill from what is already known: an approved file whose project a server published. An administrator's
-- approval wins over an automatic one, then the newest verification wins.
INSERT IGNORE INTO project_classification (server_id, project_id, classification, origin, detail, updated_at)
SELECT o.server_id, i.project_id, o.classification, IF(o.source = 'ADMIN', 'ADMIN', 'MANIFEST'), 'Backfilled from an approved file', NOW(6)
FROM classification_overrides o
JOIN public_mod_identity i ON i.sha512 = o.sha512 AND i.server_id = o.server_id
WHERE o.classification <> 'UNKNOWN' AND o.source <> 'USER_CREATED'
ORDER BY (o.source = 'ADMIN') DESC, i.verified_at DESC;
