# Architecture

`modsync-domain` defines UUID-compatible identities, evidence, classifications, dependency constraints, artifacts, immutable manifests and explainable operations. `modsync-protocol` owns versioned wire messages, HTTPS transport and atomic local configuration writes. Neither depends on Spring.

`modsync-scanner` reads ZIP/TOML/JSON metadata and hashes files sequentially. It never executes JARs, extracts archives, follows mod symlinks, or edits server storage. It rejects malformed metadata and observable directory/file changes rather than publishing partial results. Hashes are currently recomputed per scheduled scan; persistent hash caching remains an optimization.

`modsync-modrinth` batches SHA-512 identification, retrieves project/version/dependency metadata and lists compatible versions. Requests have timeouts, bounded response sizes, caching and bounded rate-limit retries. Cache state is currently in memory.

`modsync-server/suggestion` offers hints for unidentified files on demand: a Modrinth project search and, with an API key, one Claude request (official Java SDK) that picks among those results. It writes only an audit event and takes no part in resolution or publication.

`modsync-resolver` merges exact required server artifacts with approved client-only profile artifacts. It checks exact pins, loader/game compatibility, required/incompatible dependencies, filename collisions and management ownership. Cycles terminate because the complete pinned set is validated without recursive execution. Embedded providers participate in dependency checks; `--include-optional` selects server optional artifacts. Missing dependency versions block the plan; the initial implementation does not choose arbitrary versions on behalf of an administrator.

`modsync-agent` provides enrollment, local mapping configuration, scans, scheduled outbound requests, staged uploads and committed acknowledgements. Pending snapshots and progress survive process failure. One state-directory lock prevents competing scan processes.

`modsync-server` owns Spring Security, JDBC transactions, Flyway, MariaDB, ownership fencing, profile authorization, immutable manifest publication, audit events and Actuator/Micrometer. Client instance inventories (client_instance_inventory, client_instance_mods) and publication history/policy (publication_history, minecraft_servers.publication_policy) are persisted; catalog caching remains reserved.

`modsync-client` uses Picocli, Java HTTP and NIO. A per-instance lock, deterministic plan, staged downloads, SHA-512/CRC checks, backups and an installation journal support recovery. It verifies online authority immediately before apply. Only the latest transaction is directly rollback-addressable; retained backup directories require an eventual retention policy. Atomic file replacement is used; power-loss durability across all filesystems has not been established.

`modsync-client-tui` adds JLine as a separate JVM application. The standard client has no GUI/JLine dependency. `modsync-test-fixtures` provides deterministic synthetic JAR construction.

No component uses a shared cross-host mount, database access from a client, Docker socket, or an inbound scanner API. Initial protocol version is 1 and minimum component compatibility is 0.2.0 (the server rejects older `X-ModSync-Version` values with 426). See API documentation for limits and failure behavior.

## Package layout

Every module uses the base package `de.alexandermora.modsync.<module>` (for example `de.alexandermora.modsync.domain`, `de.alexandermora.modsync.protocol`). `modsync-server` is split into feature packages: `auth`, `agent`, `inventory`, `manifest`, `profile`, `catalog`, `system`, `common`, `config` and `observability`, plus `ui` (static application serving, the dashboard security chain and the JSON API in `ui.api`), `sso` (Google and GitHub sign-in), `users` (administrator user management), `publication` and `clientinventory`. Each feature owns its controller (thin, typed request bodies, returns DTOs directly rather than `ResponseEntity`) and its service. See `docs/GUIDE.md` for details.

Instance registration requires explicit game/loader metadata, checked against manifests during planning/apply/verify. This metadata must match the actual launcher configuration; ModSync does not install the game/loader or claim to detect every launcher. Verified artifact hashes are recorded separately from managed ownership so pre-existing required files are checked without being adopted for later deletion.

## Automatic mod management

- **Toolchain:** Kotlin 2.4.21 on JVM 25 with Spring Boot 4.2.0 and Gradle 9.9.3; all modules compile and test on this combination, and Dokka 2.3.0, Detekt 2.0.0-alpha.7, Spotless/ktlint and SonarScanner 7.5 run on it. Stable Detekt 1.23.8 does not run on JDK 25, which is why the alpha line is used (see `docs/development/CODE_QUALITY.md`).
- **Server publication:** after an agent commits a snapshot, `publication.AutoPublicationService` evaluates the server's policy (`MANUAL`, `REVIEW_UNKNOWN`, `TRUSTED_AUTO`) on one background thread. Only artifacts with an approved or trusted-project classification, identified by exact hash, can publish; a file Modrinth cannot identify (a private or local build) also publishes when the latest manifest already lists that exact hash as a manual artifact (no download URL) with a classification other than `UNKNOWN` (`REVIEW_UNKNOWN` additionally needs an approval of that hash); anything else is queued as `REVIEW_REQUIRED`, with the reason for every file logged. The normal `ManifestService.preview/publish` path validates dependencies and compatibility, so automatic and manual publication share all invariants. A manifest whose client-relevant requirements equal the latest revision is skipped, so no duplicate revisions exist.
- **Knowledge base:** every publication records the Modrinth-verified files in `public_mod_identity`. Automatic publication and manifest preview answer those exact hashes from it and send only the others to the lookup below; a different hash of a known project is not verified. Inheritance from it across servers runs in shadow mode only: it is noted in the publication history and decides nothing.
- **External lookup:** `ArtifactResolver` resolves a snapshot in one batched Modrinth pass into `Resolution` (identified, not found, temporarily unavailable). Only the first two are conclusions: an outage never classifies a file, and a server whose newest attempt ended that way is retried on its accepted snapshot: after 5 minutes, doubling up to an hour, on the publication thread, derived from the publication history so it survives a restart, and not during maintenance, for a `MANUAL` server, or when a manifest was published since the failed attempt began (the outage record carries the revision then in place, and the retry publishes only on top of it). One pass is queued at a time and it ends at the first server still unavailable.
- **Client inventory and coverage:** `clientinventory` stores per-instance inventories (hashes, file names, recognized project/version ids, managed flag, applied revision, policy, activity, personal profile) reported with a per-instance sequence (higher replaces, equal is an idempotent retry, lower is stale). `domain.computeCoverage` compares exact SHA-512 hashes and is combined with freshness (15 min online window, 24 h stale limit) to yield the status matrix with two queries per server.
- **Client automation:** `modsync auto` is opt-in per instance. `AutoSyncRunner` checks the cheap published revision first, then reuses `Resolver` and `Installer` unchanged; policy gates which operations may run, a running game defers installation, and every pass uploads an inventory. No broker or resident service is introduced; OS schedulers call `auto run --once`.
- **Dashboard:** the Angular application in `frontend/` is built into the server jar and served under `/ui`. `ui.api.UiApiController` exposes JSON under `/ui/api` over the same services behind a separate session/CSRF filter chain for administrators (see *Administration interface* below).
- **User management:** `ui.api.UiApiController` exposes the user endpoints under `/ui/api/users` and delegates to `users.UserManagementService`, which holds the rules (CLIENT accounts only, row lock plus audit per change, sealed `UserCommandResult`). It reuses `AuthService.createUser`, the shared `auth.AccountPolicy` and `common.MaintenanceMode`, and depends on the small `UserSessionRevoker` interface that `ui.RegistryUserSessionRevoker` implements with Spring's `SessionRegistry`. Account status (`users.enabled`) is enforced in `AuthService`, the API `Guard` and the dashboard authentication provider.

## User-created mods

`usercreated/` is the registry of personally developed mods. `AutoPublicationService` asks it (the `UserCreatedLookup` port) before any external identification: a scanned file whose loader and mod id set match an enabled registration is never sent to Modrinth and becomes a manual artifact (`user-created:<id>`, no download URL). Under `TRUSTED_AUTO` the registration classification applies and is recorded as a per-file approval; `REVIEW_UNKNOWN` still needs the approval of the exact hash; `MANUAL` is unchanged. A declared Minecraft range that excludes the server version keeps the file in review; a jar declaring none (Fabric) is accepted. The server page reads the same matching through `describe`, which records nothing; the screens are `features/user-created` in the Angular app.

## Administration interface

```mermaid
flowchart LR
    Admin[Administrator browser] -- "HTTPS /ui, /ui/api, /oauth2, /login" --> Proxy[Reverse proxy]
    Proxy --> Server["modsync-server (Spring Boot)<br/>static Angular app + /ui/api + /api/v1"]
    Client[Minecraft client / scanner agent] -- "HTTPS /api/v1 (bearer tokens)" --> Proxy
    Server --> DB[(MariaDB)]
    Admin -. "Google / GitHub sign-in" .-> Provider[Identity provider]
```

- **One runtime artifact.** `frontend/` (Angular, strict TypeScript, standalone components, signals, OnPush, lazy routes) is built by npm during the Gradle `processResources` task and packaged under `static/ui` in `modsync-server.jar`. There is no Node.js at runtime and no extra container. See [frontend development](docs/development/FRONTEND.md).
- **Styling and themes.** Bootstrap 5.3 supplies layout and components as CSS only (no Bootstrap JavaScript; Angular owns interactive state). Two themes, Valhalla Dark (default) and AMOLED Black, are Sass maps that emit both the application tokens and Bootstrap's variables, so components never hardcode colours. The choice lives in the browser only (`localStorage`, `modsync.theme`) and is applied before first paint by a same-origin script, which keeps `script-src 'self'`; the server, API and CSP are unchanged.
- **Routes.** `/ui/**` static application and client-side routes (an explicit allow-list), `/ui/api/**` session-protected JSON, `/api/v1/**` the unchanged bearer-token API for clients and agents, `/login`, `/logout`, `/oauth2/authorization/{id}` and `/login/oauth2/code/{id}` for sign-in.
- **Responsibilities.** Angular renders, navigates and calls the API; Spring Boot authenticates, authorizes, validates, audits and persists. Angular never makes an authoritative decision.
- **Authentication sequence.** Password sign-in posts a plain form to `/login`; provider sign-in is the OAuth2 authorization-code flow drawn in the [SSO guide](docs/security/SSO_SETUP.md#1-introduction). Both end in the same kind of session principal: the account id with its stored role.
- **Single-sign-on data.** `external_identities` (migration V6) links `(provider, subject)` to a user; see [DATABASE.md](DATABASE.md).
