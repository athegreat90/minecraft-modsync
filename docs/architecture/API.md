# API v1

Protocol messages are defined in `modsync-protocol/.../Protocol.kt`; domain payloads in `modsync-domain/.../Domain.kt`. Requests require `X-ModSync-Protocol: 1` and `X-ModSync-Version: 0.2.0` (or newer), except public info. Authenticated calls use a bearer token. JSON unknown fields support compatible additions; incompatible protocol/minimum versions return 426. The checked [OpenAPI contract](openapi.json) is generated from domain/protocol DTOs and an explicit route registry with `python3 scripts/openapi.py`. CI checks it with `--check`; authenticated users can retrieve it at `/api/v1/openapi.json`. Framework-level contract execution remains unverified.

| Route | Authority | Purpose |
|---|---|---|
| GET `/api/v1/info` | public | Persistent control-plane UUID and compatibility |
| POST `/api/v1/auth/login` | public, throttled | Username/password/device UUID |
| POST `/api/v1/auth/refresh` | refresh token | Rotate client session |
| POST `/api/v1/enroll` | enrollment token | Enroll one stable agent UUID |
| POST `/api/v1/admin/users` | admin | Create a client user |
| POST `/api/v1/admin/enrollments` | admin | Issue bounded-lifetime enrollment |
| POST `/api/v1/admin/enrollments/revoke` | admin | Revoke pending enrollments |
| POST `/api/v1/admin/servers` | admin | Register a logical Minecraft server |
| PUT `/api/v1/admin/servers/{id}/assignment` | admin | Transfer ownership and increment generation |
| POST `/api/v1/admin/agents/{id}/revoke` | admin | Revoke agent credentials |
| GET `/api/v1/admin/agents` | admin | Heartbeat age/freshness information |
| GET `/api/v1/agent/assignments` | agent | Authorized mapping aliases |
| POST `/api/v1/agent/heartbeat` | agent | Heartbeat and unchanged-scan confirmations |
| POST `/api/v1/agent/credentials/rotate` | agent | Renew credential with short overlap |
| POST `/api/v1/agent/snapshots` | agent | Begin/retry a bounded versioned upload |
| PUT `/api/v1/agent/snapshots/{id}/batches` | assigned agent | Idempotent indexed entries |
| POST `/api/v1/agent/snapshots/{id}/commit` | assigned agent | Validate completeness and acknowledge |
| GET `/api/v1/servers` | user | Logical servers and inventory timestamps |
| GET `/api/v1/servers/{id}/manifest?revision=N` | user | Latest or historical immutable manifest |
| GET `/api/v1/admin/servers/{id}/inventory` | admin | Current accepted snapshot |
| GET `/api/v1/admin/servers/{id}/identified` | admin | Batch Modrinth hash identification (user-created files are left out) |
| PUT `/api/v1/admin/servers/{id}/classification` | admin | Hash-specific classification and reason |
| POST `/api/v1/admin/servers/{id}/preview` | admin | Validate proposed complete artifact set; `409` when Modrinth does not know a downloadable artifact or CurseForge does not confirm a `curseforge:` one, `503` while the provider cannot answer |
| POST `/api/v1/admin/servers/{id}/publish` | admin | Validate and publish an immutable revision |
| GET `/api/v1/mods/{project}/updates?minecraft=V&loader=L` | user | Compatible version candidates. `{project}` is a Modrinth id or slug, or `curseforge:<id>`, whose newest file also carries its `changelog` (untrusted HTML); `404` when CurseForge is disabled, `503` when it cannot answer |
| GET `/api/v1/personal` | owner | Portable profiles |
| PUT `/api/v1/personal/{id}` | owner | Canonical verified client-only profile import. The id must be the 36-character UUID form (letters in either case in the path, stored lower-case; the `id` in the body must be that lower-case form, otherwise `400`); shortened spellings get `400`. User-created hashes are checked before Modrinth is contacted, again right before each batch of at most 100 hashes is sent to Modrinth, and again in the write transaction: a registration committed before a batch's check is never sent; one committed after that check, while the batch is being sent (not bounded in time: provider throttling and HTTP retries of the prepared batch can stretch it), can still reach Modrinth, but the write transaction then refuses the profile. That last check reads the write transaction's snapshot, taken before the profile's row lock, so a registration committed while the save waits for that lock is not seen by that attempt; the profile, its artifact rows and the audit event are then written in one short transaction, replayed up to twice (3 attempts, 20-120 ms apart) when MariaDB picks it as a deadlock victim or another save created the same id first. A replacement removes every previous artifact row, also rows the stored payload no longer lists and those of a stored payload that no longer decodes, which its owner can therefore replace. `409` when the id belongs to another user (ownership never moves) or an artifact is refused, with Spring's standard error body (`status`, `error`, `path`); `409` `PROFILE_PROJECT_ID_COLLISION` (JSON `Failure` body) when two artifacts' project ids differ only in letter case, which the artifact table stores as one key (Modrinth project ids are ASCII `[A-Za-z0-9_-]`; the Modrinth id validator refuses any other id with `400`, after the local rules, which refuse for example a `curseforge:` project with `409`): refused before Modrinth is contacted; as a second guard, a duplicate key at the artifact insert answers this code only when the database confirms that two submitted ids compare equal under the column's collation, and is otherwise an error; the write rolls back completely and is not replayed; ids are stored exactly as sent and never lower-cased; `503` `PROVIDER_UNAVAILABLE` when Modrinth cannot be asked; `503` `PROFILE_SAVE_BUSY` with `Retry-After: 1` when the attempts ran out or a lock wait timed out (nothing is stored). A failure whose commit outcome is unknown (lost connection), a rollback that itself failed, or a constraint violation is never replayed, even with a deadlock in its cause chain. Maintenance mode answers a plain `503` (no `Failure` body, no `Retry-After`) before authentication |
| GET `/api/v1/devices` | owner | Active device UUIDs |
| POST `/api/v1/devices/{id}/revoke` | owner | Explicit device revocation |
| POST `/api/v1/sync/reports` | device | Record installation outcome |
| GET `/api/v1/admin/servers/{id}/coverage` | admin | Coverage matrix of all client instances that selected the server against its latest manifest (hash-based, two queries, no N+1). Clients are online only if verified within 90 minutes (longer than the 15-minute loop, the 30-minute scheduler and a backed-off pass) and stale after 24 hours. |
| PUT `/api/v1/admin/servers/{id}/publication-policy` | admin | Set `MANUAL` (default), `REVIEW_UNKNOWN` (auto-publish only when every artifact's exact hash is already approved) or `TRUSTED_AUTO` (also inherit the classification the server already decided for a project, by an administrator's approval of one of its files or from an earlier manifest, and classify a file nobody decided about from Modrinth's declared client/server support, else from what enough compatible clients installed). Evaluated after each snapshot commit on a background thread; a file no provider can identify publishes only when the latest manifest already lists its exact hash as a manual artifact with a known classification (carried over unchanged); other unknown/unidentified artifacts, dependency or compatibility conflicts never publish and are queued as `REVIEW_REQUIRED`. |
| GET `/api/v1/admin/servers/{id}/publications` | admin | Publication history (outcome PUBLISHED, SKIPPED_NO_CHANGE, REVIEW_REQUIRED, TEMPORARILY_UNAVAILABLE, FAILED; a newest TEMPORARILY_UNAVAILABLE is retried automatically, and its revision is the one in place when the attempt began), policy, revision and actor; under `TRUSTED_AUTO` the detail of a review may end with `Shadow: ...` notes per file, which are informational only and are not counted against the 1000-character review list; automatic approvals are recorded as `system:auto-publish`. |
| POST `/api/v1/client/inventory` | device | Report a client instance's verified mod inventory. Per-instance `sequence`: higher replaces, equal is an idempotent retry, lower is returned with `accepted=false`. Instances owned by another device return 404. |

Snapshots allow at most 10,000 entries and 6 MiB staged encoded batches. Requests are limited to 2 MiB; the agent sends one entry per batch. Large metadata can therefore fail explicitly rather than publish incomplete state. UUID/count/hash/digest/generation/sequence checks apply transactionally. Stage cleanup/retention and general server-list pagination remain outstanding scalability work.

Publication requires every accepted inventory hash to have an explicit classification override. Submit `PublishRequest` with the latest scan UUID and complete pinned `Artifact` set. Official URLs/versions are reconstructed from Modrinth hashes; caller-supplied download URLs are not trusted. CurseForge artifacts (`projectId` `curseforge:<id>`) are verified again by the server and have `url: null` and an optional `pageUrl`. Additional exact dependencies must be included; unresolved requirements block publication. Manual artifacts use `url: null` and must match a scanned hash/size. No automatic publication occurs after a scan.

Use `scripts/admin.py --config CONFIG --method POST --data REQUEST.json --out RESPONSE.json admin/servers` after an administrator CLI login. It writes protected responses rather than printing enrollment tokens. `--secret-field token` can export an enrollment token alone to an explicitly selected protected output file. Transfer it securely to Host A, then remove it after enrollment. Do not store credentials in example requests or tracked files.

## Administration API (`/ui/api`)

Used only by the Angular administration interface; it is **not** part of the client/agent contract in `openapi.json`. Every route needs an administrator session cookie; writes also need the `X-XSRF-TOKEN` header (the value of the `XSRF-TOKEN` cookie). Anonymous calls answer `401`, non-administrators `403`, maintenance mode answers `409` for writes, and malformed bodies answer `400`. Refusals of account commands return `{"code","message"}`.

| Route | Purpose |
|---|---|
| GET `/ui/api/session` | Username and role of the signed-in administrator |
| GET `/ui/api/overview` | Servers with publication policy |
| GET `/ui/api/servers/{id}` | One server: inventory, manifest, coverage, history; each entry has `provider` (`MODRINTH`, `CURSEFORGE` or null), `projectUrl` and `autoResolved`; each manifest row has `provider`, `projectUrl` and `manualDownload`; `curseForgeStatus` is `DISABLED`, `OK`, `UNAUTHORIZED`, `RATE_LIMITED` or `UNAVAILABLE` |
| PUT `/ui/api/servers/{id}/publication-policy` | `{"policy"}` |
| PUT `/ui/api/servers/{id}/classification` | `{"sha512","classification","reason"}` |
| POST `/ui/api/servers/{id}/reevaluate` | Re-run automatic publication (also requested after every classification, at startup for servers waiting for review, and when clients change what they installed) |
| POST `/ui/api/servers/{id}/manual-publication/preview` | Preview the next revision of the accepted inventory; publishes and records nothing. `{"previewId","serverId","serverName","minecraftVersion","loader","loaderVersion","scanId","currentRevision","revision","unchanged","blockers":[{"fileName","reason"}],"files":[{"fileName","sha512","classification","source","change"}],"removed":[{"fileName","sha512","classification"}]}`. With no blockers, `files` lists exactly what would be published; otherwise every scanned file. `previewId` is null when blocked or unchanged. `404` unknown server, `409` no accepted inventory, a state that changed during the preview or maintenance; provider failures answer the typed provider codes |
| POST `/ui/api/servers/{id}/manual-publication/publish` | `{"previewId"}`: publish exactly that preview as the next immutable revision, with its history row and audit event; returns `{"revision"}`. `409` `PREVIEW_STALE` (anything it was built from changed, including a repeated confirmation) or `PUBLICATION_BLOCKED`, `503` `PROVIDER_UNAVAILABLE`, `409` maintenance. A refusal writes nothing |
| GET `/ui/api/servers/{id}/entries/{sha512}/suggestions` | Likely projects of one file, at most five per provider: `{"candidates":[{"slug","title","description","url","matchesModId","exactFile","provider"}],"advisorEnabled"}`; `exactFile` is true on the single candidate when Modrinth identifies this exact file (no search is made). `404` unknown file, `409` verified or user-created, `503` (`MODRINTH_UNAVAILABLE` or `CURSEFORGE_UNAVAILABLE`) a search failed and the others found nothing |
| POST `/ui/api/servers/{id}/entries/{sha512}/suggestions/advice` | Ask the Claude advisor: `{"slug"\|null,"reason"}`. Also `409` advisor off or maintenance, `429` daily limit, `502` Claude request failed. Approves and publishes nothing |
| GET `/ui/api/user-created-mods?q&server&enabled&page&sort` | Search the user-created mods registry (50 per page); `sort` is `name` (default) or `updated`. Refusals of registry routes answer `{"code","message"}` |
| GET `/ui/api/user-created-mods/summary` | `{"total","enabled"}` |
| POST `/ui/api/user-created-mods/bulk` | Register up to 100 files: `{"serverId","files":[{"sha512","displayName"}],"global"?,"classification"?}`; returns `{"registered","failures":[{"sha512","reason"}]}` |
| GET `/ui/api/user-created-mods/{id}` | One registration |
| POST `/ui/api/user-created-mods` | Register a file of the accepted inventory: `{"serverId","sha512","displayName","global"?,"classification"?,"sourceRepository"?,"notes"?}`. Repeating it with matching details returns the existing registration, and with a `classification` also approves the named file; `409` when the details differ, the registration is disabled, a mod id is already registered in that scope or the file declares none |
| PATCH `/ui/api/user-created-mods/{id}` | Change `displayName`, `classification` (`UNKNOWN` clears), `sourceRepository`, `notes` (blank clears), `enabled`. Never approves a file |
| POST `/ui/api/user-created-mods/{id}/disable`, DELETE `/ui/api/user-created-mods/{id}` | Stop applying, or remove. Approvals already recorded for individual files stay |
| GET `/ui/api/users?q&role&status&page` | Search accounts (25 per page) |
| GET `/ui/api/users/{id}` | One account |
| POST `/ui/api/users` | Create a CLIENT account (201) |
| POST `/ui/api/users/{id}/disable`, `/enable`, `/revoke-sessions` | Account lifecycle |
| POST `/ui/api/users/{id}/password` | `{"password","confirmation"}` |
| POST `/ui/api/users/{id}/revoke-devices` | `{"confirm": true}` (required) |
| GET `/ui/api/sso/providers` | Public: configured providers (`{"providers":["github","google"]}`) |
| GET `/ui/api/me/identities` | Linked and available providers of the signed-in account |
| POST `/ui/api/me/identities/{provider}/link` | Prepare linking; returns `{"authorizationUrl"}` |
| DELETE `/ui/api/me/identities/{provider}` | Unlink (204) |
