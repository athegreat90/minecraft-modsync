# MariaDB and disaster recovery

The stack pins MariaDB 11.4.14 in the 11.4 LTS series. Review security updates before enabling publication; image digest pinning and scanner results are release gates. Connector/J and Flyway's MySQL/MariaDB support are included. Only MariaDB Testcontainers is used for database integration tests; H2 is not a substitute.

Schema migrations use InnoDB, utf8mb4, UUID identities, foreign keys and transactional ownership/snapshot operations. The application pool is limited to five connections. Flyway runs on startup and must validate successfully after restore. Never edit an applied migration; add a new numbered migration.

## Consistent export and import

Stop application writes (maintenance mode plus stopping writers is recommended). Freeze schema/deployment changes during export. `--single-transaction` provides a consistent InnoDB snapshot; it does not make concurrent DDL safe.

```sh
scripts/backup/export.sh docker/server/compose.yaml /secure/backup/modsync.sql
# On an isolated destination with the same MariaDB major version:
MODSYNC_RESTORE_CONFIRMED=fresh-database scripts/backup/import.sh docker/server/compose.yaml /secure/backup/modsync.sql
```

Keep the `.sha256` file beside the export. Checksums detect accidental corruption, not malicious replacement: protect or sign backup storage independently. Utilities run inside the MariaDB container and obtain credentials from mounted secret files. For another service name set `MODSYNC_DATABASE_SERVICE`. Dumps contain password hashes, device/agent credential hashes and personal data: encrypt backups and restrict access. Verify database secret file permissions allow the container process to read them.

Retain Compose configuration, secret sources, trusted CA configuration, reverse-proxy certificates/keys and any authentication key material introduced later. This initial opaque-token design has no separate token-signing key; control-plane identity and credential hashes live in the database. Never copy live MariaDB files as the sole backup. Persistent volumes survive normal `compose down`; `down --volumes` destroys them and is only used by disposable tests.

Restoration validation must check Flyway history, control-plane UUID, user login, an existing agent credential, server/assignment UUIDs, historical manifests, profiles and device access. The distributed harness exports into an isolated second MariaDB container and switches to a replacement backend with the restored database. This drill is not yet executed here.

Keep major-version upgrades separate from relocation. Roll back by stopping destination writers before restoring routing to the original database/application pair. If destination writes occurred, reconcile or restore those changes first; never let two unfenced control planes accept writes independently.

## Mod updates (V11, V12)

- `mod_update_check` (V11): the last check of each server (the snapshot it was made from and the results as JSON).
- `mod_update_plan` (V12): immutable previews, valid for 30 minutes.
- `mod_update_job` (V12): jobs with state, fence, lease and last report. `idempotency_key` is unique, and the unique `active_server` column enforces one unfinished job per server.
- `minecraft_servers.updates_allowed` and `agent_capabilities` (V12): the administrator's switch and what the assigned agent says it can do.

Both migrations only add tables and columns, so the previous application version keeps working against the migrated schema.

## Unresolved files of an evaluation (V10)

`publication_history.unresolved` (nullable `TEXT`) holds, as a JSON object of file name to `NEEDS_REVIEW` or `PENDING_PROVIDER`, the files an evaluation could not judge and why. The server page reads it for the newest evaluation of the accepted snapshot to tell a file only a person can classify from one automatic publication is still settling. Rows written before the migration have none, which reads as "not known". The migration only adds a column; to roll back, back up the database, deploy the previous server image, drop the column and delete the version 10 row from `flyway_schema_history`.

## Project classification (V9)

`project_classification` keeps, per server and provider project id, what the server decided about the whole project: `classification` (never `UNKNOWN`), `origin` (`ADMIN` when an administrator approved a file of the project, `MANIFEST` when it was inherited from a published manifest), a short `detail` and the time. Under `TRUSTED_AUTO` a new file of a project with a row inherits its classification, whatever the file name or hash and whether or not a manifest still lists the project. Only an `ADMIN` decision replaces an `ADMIN` row; inferred decisions only fill projects nobody decided.

The same migration adds `classification_overrides.source` (`ADMIN`, `AUTO` for approvals automatic publication recorded, `USER_CREATED` for user-created registrations; every earlier row is classified from its reason text and nothing is deleted or rewritten) and backfills `project_classification` from approved files whose project a server already published (`public_mod_identity`). Projects known only from the latest manifest are added by the next evaluation.

The migration only adds. To roll back, back up the database, deploy the previous server image, then drop `project_classification` and `classification_overrides.source` and delete the version 9 row from `flyway_schema_history`; hash approvals and manifests are unaffected, and a version 9 database also runs on the previous server image.

## Public mod knowledge base (V8)

`public_mod_identity` keeps, per server and exact SHA-512, each provider-verified artifact that server published: project id, version id, classification, provenance, publication time and the provider metadata (JSON, without classification). CurseForge ids are stored as `curseforge:<id>`; Modrinth ids contain no `:`, so they cannot collide, and CurseForge support needs no migration. Manual and user-created artifacts are never recorded. It is not backfilled from earlier manifests.

The same migration adds the nullable `publication_history.shadow` column, which holds shadow mode notes apart from `detail`.

The migration only adds. To roll back, back up the database, deploy the previous server image, then drop `public_mod_identity` and the `shadow` column and delete the version 8 row from `flyway_schema_history`; the knowledge is rebuilt by later publications, and manifests and approvals are unaffected.

## User-created mods (V7)

`user_created_mods` holds the mods an administrator declared as their own, per server or `global` (`scope_key`). `identity_key` is SHA-256 of the loader plus the sorted mod ids, so a registration survives rebuilds and renames. `user_created_mod_ids` keeps one mod id in at most one registration per scope and is removed with its registration. Changes are audited in `audit_events` (`user-created-registered`, `-updated`, `-disabled`, `-removed`).

The migration only adds the two tables. To roll back, back up the database, deploy the previous server image, then drop `user_created_mod_ids` and `user_created_mods` and delete the version 7 row from `flyway_schema_history`; registrations are lost, classification approvals recorded for files stay.

## External identities (V6)

- `external_identities(id, user_id, provider, subject, linked_at)` links a local account to a Google or GitHub identity. `UNIQUE(provider, subject)` means one provider identity belongs to one account; `UNIQUE(user_id, provider)` limits an account to one identity per provider. `subject` is the provider's immutable id (Google `sub`, GitHub numeric id); e-mail addresses are never stored. `user_id` references `users(id)`.
- The migration is additive and empty after the upgrade, so nobody can sign in with a provider until an administrator links an identity. Flyway Community has no undo: restore the pre-upgrade backup, or `DROP TABLE external_identities` (it only disables provider sign-in; password sign-in is unaffected). To unlink in an emergency: `DELETE FROM external_identities WHERE user_id = '<uuid>' AND provider = 'google';`.

## User status (V5)

- `users.enabled BOOLEAN NOT NULL DEFAULT TRUE`: disabled accounts keep their rows and every reference but cannot log in, refresh or use tokens. The migration is additive; existing accounts stay enabled.
- Flyway Community has no undo. To go back, restore the pre-upgrade backup. Dropping the column (`ALTER TABLE users DROP COLUMN enabled`) is possible, but a server build without V5 does not enforce it: review and delete the credentials of disabled accounts first.

## Client inventory (V2)

- `client_instance_inventory`: one row per registered client instance with Minecraft/loader metadata, selected server, sync policy, activity, applied manifest revision, monotonically increasing report `sequence` and verification time.
- `client_instance_mods`: installed artifacts per instance keyed by SHA-512, with file name only (no local paths), recognized Modrinth project/version ids and managed/unmanaged ownership.


## Publication policy (V3)

- `minecraft_servers.publication_policy` (`MANUAL` default, `REVIEW_UNKNOWN`, `TRUSTED_AUTO`).
- `publication_history`: one row per automatic evaluation with outcome, published revision, detail and actor; identical effective client requirements never create a new manifest revision.

