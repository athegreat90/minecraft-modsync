# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Development prereleases are
published automatically from `main` as `v<version>-dev.<UTC timestamp>.<sha>` (see `RELEASES.md`).

## [Unreleased]

### Changed

- The dashboard stylesheet now compiles only the Bootstrap grid classes, utility values and button variants that the templates use, to reduce the initial bundle. No feature, template or route changes.
- The player installation guide now starts from a published release and requires checksum verification before extraction. Building from source is optional.
- **Breaking for scripts:** the client's `servers list`, `mods list` and `sync apply --dry-run` now print readable text within 80 columns. Add `--json` to get machine-readable output; `mods scan`, `sync plan` and live `sync apply` print as before. See [Readable and JSON output](docs/USAGE.md#readable-and-json-output-changed-in-0250).

### Added

- `--json` on the client's `servers list` (the server response unchanged), `mods list` (the same output as `mods scan`) and `sync apply --dry-run` (the planned operations as an array). `sync apply --json` without `--dry-run` is refused before anything happens.
- Every client command and group has a description and answers `--help`. Client help is no longer colored.
- The server page's mods table can be sorted by name, status or provider and filtered by provider and status across all pages, with **Reset view**. Filters, sort and page are kept in the address, so they survive reload, back, forward and shared links. **Classify** now opens directly below the file's row. The classification API is unchanged.
- Administrators can publish a manifest from the server page. **Preview manifest** shows the target, every scanned file with its full SHA-512, what changes and what blocks the publication, without publishing anything; **Publish revision N** then publishes exactly that preview. It is refused once the inventory, an approval, the publication policy or the manifest changed. Files no mod provider knows are published as manual files; a file whose provider could not be asked blocks the publication. Manual publications from the dashboard appear in the publication history. The script API, automatic publication and the database schema are unchanged.

### Fixed

- A JAR with more than 100,000 entries, or with a scanned metadata entry (the manifest included) over 1 MiB, now names the file and a recovery action and ends with `[JAR_TOO_MANY_ENTRIES]` or `[JAR_METADATA_TOO_LARGE]`. The limits are unchanged.
- A JAR that cannot be accepted now always ends its error message with a stable code such as `[JAR_TRUNCATED]` or `[JAR_METADATA_INVALID]`, also available as `JarScanException.code`. Oversized, unsafely named, symlinked and concurrently modified JARs now name the file and a recovery action instead of a generic message. The scan still fails as a whole; standard output, JSON output and exit codes are unchanged. See [Troubleshooting](docs/USAGE.md#9-troubleshooting).
- Dashboard content is now centred and at most 1600 px wide, so table actions stay near their rows on very wide screens. Short mod ids in My mods no longer break on desktop screens. On phones narrower than 576 px the header stays compact, and the user name and theme switch are in **Menu**. Server and user pages now have one **Back** link above the title.
- Check boxes in the dashboard are now 24 px, and standalone targets are at least 24×24 px or have enough clear space around them (WCAG 2.5.8). **Classify**, **Mark as mine** and editing a registration focus their first field. **Escape** closes them, and a manual publication preview that is not being published, like **Cancel** does: it submits nothing and does not stop or undo a request already sent. Focus then returns to the button that opened them. **Classify** now starts on **Classification** instead of **Reason**.
- The dashboard and user pages show publication policies and roles as readable labels, and count one user-created mod or active device in the singular.
- Provider failures, including mod update statuses and **Find project**, now say what happened and what to do next. A server page that cannot be loaded keeps its heading and offers **Retry**, which reads it again without reloading the page.
- A server without an inventory explains the scanner agent setup and links to it instead of showing `0 of 0`. The usage runbook now describes the web UI.

- A long publication history no longer pushes the mods off the server page. **Server mods** now comes first, links at the top jump to the mods and to the history, and the history opens on request with five attempts per page and the complete detail of each attempt. **Re-evaluate now** and the temporary provider failure moved to the top of the page.
- Switching from one server page directly to another now loads the other server and drops the filters, open forms, messages and late answers of the previous one.
- The `modsync-client-tui` start scripts no longer print JVM native-access warnings on launch. At its prompt, `help` now lists the client commands and `exit` leaves like `quit`.

- Mod updates now counts every installed mod once, including unavailable and blocked results, across all pages and filters.

- Automatic publication now treats a provider outage or refusal at any step of one evaluation, including the manifest preview, as temporary: it shares one 40-second provider budget, records a sanitized `TEMPORARILY_UNAVAILABLE` attempt for the same snapshot, and stores no approval, project classification, verified file, audit event or manifest until the retry succeeds. Conflicts of its own still need review and keep their approvals.

- Catalog lookups and personal profile saves now share one provider deadline per request and return sanitized, typed provider errors instead of unexpected HTTP 500 responses.

- Invalid provider replies no longer poison lookup caches. Refused Modrinth lookups cannot authorize fallback or automatic publication based on client observations.

- Provider requests now time out even when a successful response stalls after its headers. A response over 8 MiB is treated as an outage on success and is never cached.
- A provider's `429` or `5xx` answer is now acted on as soon as its headers arrive: a slow, failing or oversized error body can no longer hide the status, delay or retry, and concurrent rate-limit resets and queued or interrupted requests are counted and delayed correctly.
- Scanning mods or planning a sync now identifies the unreadable, corrupt, or malformed JAR by its filename and explains how to recover, without exposing local paths or leaving a partial scan or plan.

- Opening My mods directly, reloading it or opening it in a new tab now loads the dashboard at `/ui/user-created` for signed-in administrators.
- Saving personal profiles at the same time no longer fails with HTTP 500 (MariaDB deadlocks). A new profile is now inserted without first locking the empty spot of its id, its artifact rows are no longer deleted before they exist, and a write chosen as a deadlock victim is replayed up to twice in a fresh transaction. Ownership never moves: a profile id that another user created first is refused with `409`.
- Saving a personal profile no longer holds a database lock or connection while Modrinth is asked: every artifact is checked first, then the profile, its artifact rows and the audit event are written in one short transaction.
- One profile has one id. A personal profile id in upper case is the same profile as its lower-case spelling and is stored lower-case; shortened UUID spellings (`1-1-4000-8000-1`), which used to create separate rows, are refused with `400`. Rows already stored under such a spelling are listed as before but can no longer be updated.
- A mod the administrator registered as user-created is no longer sent to Modrinth by a profile import while earlier artifacts are being looked up: the registry is checked before Modrinth is contacted and again right before each batch of at most 100 hashes is sent, besides the final check before anything is stored.
- A profile save that failed with an unknown commit outcome (lost connection), a failed rollback or a constraint violation is no longer replayed when a deadlock also appears in its cause chain.
- Replacing a personal profile whose stored artifact rows no longer matched its payload (rows left over by an older version or a manual change, or a payload that no longer decodes) now stores exactly the new artifacts; such a profile can again be replaced by its owner.
- Replacing personal profiles whose ids sort next to each other at the same time deadlocks far less often in MariaDB (none in our local tests, against several per hundred saves before; a deadlock is still replayed). A replacement now deletes its previous artifact rows by exact key, so a healthy profile no longer locks the neighbouring profile's rows (a profile whose rows do not match its payload, or a save that read an outdated row count, still deletes by profile id); isolation and retries are unchanged.
- A personal profile listing two project ids that differ only in letter case (for example `CaseX` and `casex`) no longer fails with HTTP 500. It is refused with `409` and the JSON code `PROFILE_PROJECT_ID_COLLISION`, the stored profile stays as it was, and project ids are still stored exactly as sent. No schema change.

- A session that ends while an administrator is using a page, or a protected page opened without a session, now opens sign-in and returns to that same page, with its filters, sorting, pagination and fragment, once after signing in. An expired session shows a notice. Only application pages are used as return targets; external, malformed or sensitive ones, and any stale target, lead to the start page. A refused write is never sent again: a session that still answers shows a refusal alert, a non-administrator is told that the account is not an administrator, and a failed session check signs no one out.

### Changed

- A personal profile save with artifacts no longer opens two extra read-only database transactions. The ownership and user-created checks before Modrinth is asked, and the check before each batch of hashes, are now single statements, which saves about ten statements per save with one hash batch (an uncontended 3-artifact replacement sends 18 instead of 28). Every check still runs where it did before.
- `PUT /api/v1/personal/{id}` answers `503` with a JSON `Failure` body instead of `500` when Modrinth cannot be asked (`PROVIDER_UNAVAILABLE`), and `503` with `Retry-After: 1` when the save kept colliding with other saves or waited too long for a lock (`PROFILE_SAVE_BUSY`). Nothing is stored in either case, and repeating the request is safe. Documented in the OpenAPI contract. No schema change; nothing to migrate.

## [0.22.1] - 2026-12-13

Internal refactor, no behaviour, API, wire or schema change; nothing to migrate.

### Changed

- The server reads its data through Spring Data JPA instead of hand-written `SELECT` statements (`JdbcTemplate`), one file at a time. Writes (`INSERT`, `UPDATE`, `DELETE`) are unchanged. Converted so far: the bootstrap user check, the control-plane id of `/api/v1/info`, the stored snapshot size (HQL `octet_length`), every read of the client inventory (the per-instance row lock is now `@Lock(PESSIMISTIC_WRITE)`), the publication policy and history, the mod-update plans, jobs and settings (the active-job count no longer needs a native query), the inventory health gauges and the bearer-token lookups of the request guard.

## [0.22.0] - 2026-12-13

No API, protocol or database change; nothing to migrate. `auto.json` gains two optional fields, so older settings files keep working. Server and clients may be upgraded in any order; the "online" fix needs both, because the server now tolerates silence and the client now reports on every pass.

### Fixed

- An idle client showed as `Offline` on the server although its computer was on. A pass that found nothing to do sent no report, and the server only calls a client online for 15 minutes after a report, while the scheduler task runs every 30. Such a pass now sends a check-in (a fresh inventory, nothing is planned or installed; the 24 hour full check is unchanged), and the server calls a client online for 90 minutes after its last report (15-minute loop, 30-minute scheduler, backed-off pass).

### Added

- Diagnostics. The client no longer swallows a failed inventory report: it logs it with the cause, logs the server's answer, and `auto status` shows `last report: <time> OK|FAILED: <cause>`. The server logs every accepted report and every ignored retry (instance, sequence, activity, number of mods; no file names) and a `back online ... was silent for N min` line when a client returns after more than the online window.
- The server page shows when each client was last seen, with its age (`12 min ago`), or `never`; the column is now called "Last seen".

## [0.21.0] - 2026-12-13

Client-only change; no server API, protocol or database change, nothing to migrate. `auto.json` gains one optional field that defaults to off, so older settings files keep working.

### Added

- `modsync auto approve-removal --instance NAME --always` (and `auto enable --auto-remove-older-duplicates`) approve in advance every unmanaged older duplicate of a mod, so an update such as `BiomesOPlenty ...0.18.jar` next to `...0.21.jar` no longer leaves the pass pending with "removing it needs your approval". The file is moved to the usual recoverable backup. `--clear` forgets it; `auto status` shows it. Off by default.
- The pending reason now also names `--always`.

### Unchanged

- A duplicate that is newer than the published version, or whose newest version cannot be established, stays pending; without the standing approval the behaviour is exactly as before.

## [0.20.1] - 2026-12-13

No server API, protocol or database change; nothing to migrate.

### Fixed

- The `trivy fs` step in `ci.yaml` and `release.yaml` no longer fails with HTTP 429 from Maven Central: Trivy now resolves POM parents through the trusted Google mirror (`.github/trivy.yaml`). The release workflow keeps its own copy of the file, so historical sources are still scanned with it.

### Changed

- Trivy is pinned to v0.77.0 (source scan, image scans and cache keys). Severity, exit code and scanners are unchanged.

## [0.20.0] - 2026-12-12

Database migration `V13__client_activity_detail.sql` (adds one nullable column); it applies at server start and needs no manual step. Additive contract: an older client sends no detail and an older server ignores it, so server and clients may be upgraded in any order. To roll back the server, run the previous image; the extra column is ignored.

### Added

- A client now tells its server why its last automatic pass stayed pending or failed. The reason is stored with the instance (`client_instance_inventory.activity_detail`, at most 300 characters, control characters removed by the server) and the coverage table of the server page shows it under the status, rendered as plain text. `ClientInventoryReport.detail` and `CoverageRow.detail` are optional fields.

## [0.19.8] - 2026-12-12

No server, protocol or database change; nothing to migrate.

### Fixed

- The agent logged "Update job could not be processed (IllegalStateException)" and "Scan or delivery failed (attempt n)" as warnings while the server was restarting, and hid the cause. A restarting or unreachable server (connection problem, timeout, HTTP 502, 503 or 504) is now one info line that says so and keeps retrying with the same backoff; every other failure is still a warning and now carries its class and message (one line, 300 characters).

### Changed

- A request that gets a status outside 200..299 now throws `ApiStatusException`, an `IllegalStateException` with the same message as before, so callers and `describeFailure` behave as they did.

## [0.19.7] - 2026-12-12

No server, protocol or database change; nothing to migrate. Older `auto.json` files load unchanged.

### Added

- `modsync auto approve-removal --instance NAME FILE...` (and `--clear`): approves, by file name, the removal of an unmanaged older duplicate such as an older copy you installed yourself. Automatic passes then move it to a recoverable backup under any automatic policy. Before this, automatic mode could not carry out that removal at all.

### Fixed

- The pending reason of an automatic pass named only the blocking files. It now also lists the operations the consented policy refuses (for example the removal of an older managed copy under `AUTO_APPROVED_INSTALL`) with the `auto enable` command that widens the policy, and prints the `auto approve-removal` command for a duplicate that needs approval.

## [0.19.6] - 2026-12-12

No server, protocol or database change; nothing to migrate.

### Fixed

- A failed automatic pass kept only the exception's class name, for example `IllegalStateException`, so the cause could not be found afterwards. `auto status` now shows the class and the message on one line (cut at 300 characters). The text stays on the computer and is never sent to the server.

### Added

- `auto.log` in the client state directory: one line per automatic pass, with the time, instance and outcome. A scheduler discards the console output, so this file is the only trace of an unattended pass. It starts over above 256 KiB. `auto status` prints its path.

## [0.19.5] - 2026-12-12

No API, protocol or database change; nothing to migrate.

### Fixed

- Single sign-on was missing from the native server image: the provider list was empty and Google/GitHub sign-in did not appear, although the credentials were set. Spring AOT evaluates a `@ConditionalOnExpression` while the image is built, on a machine without credentials, and removed the SSO configuration for good. The provider registry now always exists, empty when no credentials are configured, and is filled at start. The JVM image was never affected.

### Added

- A repository test that fails when server code uses a build-time condition (`@Conditional...` or `@Profile`).

## [0.19.4] - 2026-12-12

No server API, protocol or database change; nothing to migrate.

### Fixed

- `frontend/package-lock.json` of 0.19.3 was damaged by the version bump: a blanket replacement of `0.19.2` also rewrote unrelated dependency data (`@humanfs/core` 0.19.2 became a version that does not exist, and about 130 `node` engine ranges changed), so `npm ci` failed with a 404 in CI. The lock file is restored and only its two project version lines change. 0.19.3 never reached `main`.

## [0.19.3] - 2026-12-12

No server API, protocol or database change; nothing to migrate. Native image only.

### Fixed

- The first native image was refused by the Trivy scan (53 HIGH findings, almost all unfixed `util-linux` entries of `debian:trixie-slim`), so nothing was published. The runtime base is now `ubuntu:noble` (same distribution and glibc 2.39 as the build runner), with its OS packages refreshed in one `RUN apt-get upgrade`, as the JVM image does with `apk upgrade`. Locally the same Trivy version reports no HIGH or CRITICAL finding. The scan still runs before any public tag exists and still fails the workflow on findings.

## [0.19.2] - 2026-12-12

No server API, protocol or database change; nothing to migrate. CI only.

### Fixed

- The `native-server` workflow never started after a release: `reconcile` dispatches releases with the repository token, and GitHub does not fire `workflow_run` for runs created that way. It now also runs hourly (`47 * * * *`) on the newest published, non-draft development release, and can still be dispatched with a SHA. A repeat run for an unchanged input set only moves `latest-native`. `release.yaml` is unchanged, so the JVM release does not wait for anything.

## [0.19.1] - 2026-12-12

No server API, protocol or database change; nothing to migrate.

### Fixed

- The native-image plugin is now applied to the server only with `-PnativeServer` (what the `native-server` workflow passes). Applied always, it added AOT and reachability-metadata tasks to every `check` and to the JVM release, and they failed in `validate` on a parallel dependency resolution. Ordinary builds and the JVM release are back to the same task graph as 0.17.3 (verified with `--dry-run`: no AOT or native task). A policy test pins it.

## [0.19.0] - 2026-12-12

No server API, protocol or database change; nothing to migrate. The JVM images, `validate`, `development-release` and Sonar are unchanged and do not wait for anything new.

### Added

- Optional native server image: `ghcr.io/<owner>/minecraft-modsync-server:<version>-native`, `:native-<input id>` and `:latest-native` for linux/amd64 and linux/arm64, built by the new `native-server` workflow after a JVM release is published. See `DOCKER.md`. Each architecture is compiled once on a native runner, smoke-tested against MariaDB, packaged by `docker/server/Dockerfile.native` (packaging only) and scanned with Trivy before its tags become public.
- Unchanged build inputs reuse the earlier native image instead of compiling again (`scripts/release/native_inputs.py`).
- `scripts/integration/native_smoke.py`, `scripts/release/publish_native.py` and a workflow policy test that pins the native pipeline off every existing critical path.

### Changed

- `docker/server/entrypoint.sh` starts `/app/modsync-server` when that file exists (the native image) and `java -jar` otherwise, so the JVM image behaves as before.

## [0.18.0] - 2026-12-12

No server API, protocol or database change; nothing to migrate. The JVM server, its image and its build are unchanged.

### Added

- The server can now be compiled to a GraalVM native executable (`./gradlew :modsync-server:nativeCompile`). Verified on Windows: it boots in about 1.3 s, applies all 12 Flyway migrations, starts Hibernate, serves `/actuator/health` (`UP`) and signs in with the bootstrap administrator and calls an authenticated API. A native Docker image and its release workflow follow in later versions; nothing publishes a native server yet.
- `NativeImageHints` registers, for the native image only, the Tomcat protocol classes, the `java.lang.management` data types and the `java.lang.reflect` types that Tomcat, Micrometer and kotlin-reflect reach by reflection. Each entry is a class a native run needed; there is no package-wide hint.

## [0.17.3] - 2026-12-12

No server API, protocol or database change; nothing to migrate. CI tooling only.

### Added

- `scripts/ci/baseline.py` records a reproducible GitHub Actions timing baseline (wall clock per workflow and event, per job, total runner seconds, P50/P90/P95 only where the sample size supports them; cancelled and failed runs are counted apart). The first baseline is saved in `docs/performance/baseline-2026-12-12.json`, the reference for the native server work.

## [0.17.2] - 2026-12-12

No server API, protocol or database change; nothing to migrate. Front end only.

### Fixed

- Mod updates: after an approved update was applied, the table kept showing the old versions and "Update available" until you clicked "Check for updates". The page now checks again once, by itself, when a job it was following finishes and the inventory changed.
- Mod updates: the status of the selected updates is now shown where you work. An "Update in progress" card above the table says what the job waits for (the agent, or the Minecraft server to stop), shows the file count while it applies, and lists the files it replaces. The affected rows show "Update pending" instead of "Update available" and cannot be selected twice.

## [0.17.1] - 2026-12-12

No server API, protocol or database change; nothing to migrate.

### Fixed

- **"Approve and apply" looked broken when it could not be used.** On the *Mod updates* page the button stays disabled until updates are enabled for the server and the assigned agent reports it may write, but the reason was only in the *Applying updates* card above the list, so a disabled button gave no hint. The preview now says, next to the button, which of the two is missing and what to do (*Enable updates*, or map the server on the agent host with `--allow-updates --world <directory>`).

### Changed

- **Browser test for mod updates.** `frontend/e2e/mod-updates.spec.ts` drives preview and approval in a real browser (Dark and AMOLED): one request for rapid clicks, no size change while busy, a refused approval says why, problems block approval. Tests only.

- **Role boundary test for the update API.** A signed-in non-administrator gets 403 on every mod update endpoint (both reads, check, plans, enable, approve, rollback, cancel, close). Tests only.

- **Cache bypass tests for the providers.** A forced update check (`Check again without cache`) is now pinned to ask Modrinth and CurseForge again although their answers are cached. Tests only.

- **Sign-in throttling is tested.** `LoginThrottleFilter` (10 password or provider sign-in submissions per address and minute, 429 above) had no test. It takes an optional clock so the minute window can be tested; behaviour is unchanged.

## [0.17.0] - 2026-12-11

Database migrations `V11` and `V12` are additive and run on server start. Protocol stays 1: older agents keep scanning and older servers ignore the new heartbeat field. Agents stay read-only unless you opt a server in.

### Added

- **Mod updates in the web interface.** Each server has a *Mod updates* page that checks Modrinth (and CurseForge when enabled) for versions compatible with the server's Minecraft and loader version. Stable and pre-release versions are shown separately, and a check that could not reach a provider says so instead of reporting "up to date". Registered user-created mods are never sent to a provider.
- **Preview, approve, follow and roll back.** A preview lists the exact file changes, including required dependencies, without touching anything. Approved updates are persistent jobs with progress and history; the latest completed update can be rolled back.
- **Optional writing agent.** `map ... --allow-updates --world <dir>` plus `docker/agent/compose.updates.yaml` let the agent apply approved updates: every download is verified, originals are backed up, files change only while Minecraft is stopped, and an interrupted job is finished or undone. The agent never stops or starts the server.
- CurseForge files are never downloaded automatically; the page links to the provider so you can install them by hand.

### Fixed

- **A Maven Central HTTP 429 failed pull request validation** until someone re-ran it. Validation now retries through the Google Maven mirror, as releases already did. Both use `scripts/ci/gradle_retry.py`, which retries only when Gradle could not download from a repository, never for compile, test, formatting or dependency verification failures. See `docs/development/DEPENDENCY_RESOLUTION.md`.

## [0.16.2] - 2026-12-10

No server API or database schema change; nothing to migrate. `auto.json` gains an optional `lastReason` field that older clients ignore.

### Fixed

- **`modsync auto status` did not say why synchronization was pending or failed.** The reason was only printed by `auto run`, which a scheduled task discards. It is now saved and shown on a `reason:` line, and cleared by the next successful pass. A failure before the pass starts (for example, an expired login) is still not saved.

## [0.16.1] - 2026-12-10

No runtime API, CLI, or database schema change; nothing to migrate.

### Fixed

- **CurseForge project search returned unrelated mods** above the one searched for (searching "waystones" did not show Waystones). Results are now sorted by popularity. File identification was never affected.
- **The API request log printed an internal object name** instead of the method, status and correlation id, because the servlet filter's own `logger` field shadowed the Kotlin one.

## [0.16.0] - 2026-12-10

CurseForge support, built in steps on this branch; each change is listed here when it lands. No database migration and no protocol change: every new field is optional.

### Changed

- The retry, rate-limit and cache handling of the Modrinth client moved to a shared `ProviderHttp` (`modsync-protocol`) so every mod provider behaves the same. No behaviour change.
- Review reasons no longer name Modrinth only: "A mod provider is temporarily unavailable…" and "No mod provider can identify this file…".

### Added

- **CurseForge identification on the server, off by default.** With `CURSEFORGE_ENABLED=true` and `CURSEFORGE_API_KEY` (or `CURSEFORGE_API_KEY_FILE`, see `docker/server/compose.curseforge.yaml`), a file Modrinth does not know is identified through CurseForge and published without a download URL, with a link to its official page; players download it themselves. A Modrinth outage never falls through to CurseForge, several matching projects need manual review, and the manifest preview re-verifies every CurseForge artifact. A CurseForge dependency is satisfied by a Modrinth file only when it is verifiably that project's file. Check the CurseForge API terms before enabling it.
- **The client says where to get a CurseForge file.** A manual-download step names the official `https://www.curseforge.com/` page; any other link is not shown. Documented in `docs/USAGE.md` (setup, behaviour, API terms) and the architecture, security, API and networking documents.
- **Provider-aware admin UI.** The server page marks each file as "Modrinth verified", "CurseForge verified" (with "Manual download required"), "Unknown provider" or "Provider unavailable", links official project pages, and says when CurseForge is disabled, refuses the key or cannot be reached. "Find on Modrinth" is now "Find project".
- **CurseForge in the admin tools.** When enabled, project suggestions (and the Claude advisor) include CurseForge candidates, marked with their provider; `GET /api/v1/mods/curseforge:<id>/updates` lists compatible CurseForge files with the changelog of the newest one; the server page data names each file's provider, its official page and how CurseForge is doing (`curseForgeStatus`); and `modsync.curseforge.requests`, `.failures` and `.cache` are exported.
- **CurseForge API client (new module `modsync-curseforge`).** Identifies files by fingerprint and accepts a match only when size and SHA-1 also agree; reads project pages, dependencies, compatible files (all pages), changelogs and search results. It never downloads files.
- **Agent hashes for CurseForge.** The agent now also sends each file's SHA-1 and CurseForge fingerprint (`ModEntry.sha1`, `ModEntry.curseForgeFingerprint`). The inventory digest is unchanged, so after upgrading the agent re-sends an unchanged inventory once. Older agents keep working.
- **Provider-aware artifacts.** CurseForge ids are namespaced (`curseforge:<id>`), and `Artifact.pageUrl` can carry the official page of a file that has no download URL. Older clients ignore it.

### Fixed

- **User-created mods could still reach Modrinth** through the catalog identification of a server's inventory, a manual manifest preview and a personal profile. All three now leave them out or refuse them.
- **Pull request Sonar scan (`scripts/ci/verify_sonar_run.py`)** accepts the `modsync-curseforge` module and leaves out of the scanner settings any listed module the branch does not have. The script runs from `main`, so it has to know a module before the pull request that adds it can be scanned.
- **Flaky theme tests.** The user-created accessibility tests left the AMOLED theme in the shared document and `localStorage`, so the theme tests failed whenever they ran afterwards. They now clean up.
- **Release integration check (`scripts/integration/distributed.py`)** picked the client distribution with `modsync-client-*.zip`, which also matches `modsync-client-tui-*.zip`; depending on the directory order of the runner the client image could ship the TUI and fail with `/opt/modsync/bin/modsync-client: not found` (release `ef1bd5ca`, passed on retry). The selection is now exact and covered by `scripts/integration/test_distributed.py`, which `validate` runs.
- **Release builds (`release.yaml`)** retry the Gradle `check` and native steps up to three times, but only when the log shows a repository rate limit, a 5xx or a network timeout (Maven Central answered `429` to four release runs on 2026-12-09 and 2026-12-10, and a retry from the same throttled address did not help). The first attempt uses Maven Central only; attempts 2 and 3 add the Google-hosted Maven mirror through `MAVEN_MIRROR_URL`, and `gradle/verification-metadata.xml` still checks every artifact. Compile, test and verification failures still stop at once, and the last attempt no longer sleeps before failing.

## [0.15.2] - 2026-12-09

No runtime API, CLI, or database schema change; nothing to migrate.

### Fixed

- **Pull-request SonarQube analysis (`ci.yaml`, `scripts/ci/verify_sonar_run.py`)** could never pass `validate-artifacts`: the `sonar-inputs` artifact also carried `build-logic/**` classes (the `**/build/classes/kotlin/main/**` glob) and each module's `META-INF/*.kotlin_module`, and the allow-list rejected both with `Disallowed file in sonar-inputs artifact`. The artifact now lists `modsync-*` modules only, the allow-list accepts the Kotlin module metadata, and `test_verify_sonar_run.py` pins the real layout and that `MODULES` matches `settings.gradle.kts`. Reproduced and re-verified against the artifact of run `48378919335`.
- **Release reconciliation (`reconcile.yaml`)** only reacts to a `validate` run triggered by a `push`: `branches: [main]` also matches a fork pull request from a branch named `main`, which skipped the tip-validation step of the manual and hourly paths.

## [0.15.1] - 2026-12-09

No runtime API, CLI, or database schema change; nothing to migrate.

### Changed

- **Release reconciliation (`scripts/release/reconcile.py`, `state.py`, `.github/workflows/reconcile.yaml`)** now verifies published releases using GitHub API `asset.digest` checksums, bulk `git show-ref` / `git cat-file` lookups, concurrent verification (`ThreadPoolExecutor`), and direct GHCR Registry v2 HTTP `HEAD` manifest checks instead of downloading every release asset and running Docker Buildx.
- **Server integration tests (`SharedMariaDb`, `Security.kt` `Clock` injection)** share a single JVM-scoped `MariaDBContainer("mariadb:11.4.14")` with an isolated schema per test class and advance a test `Clock` in `ApiFlowIntegrationTest` instead of sleeping across wall-clock minute boundaries.
- **CI and release builds (`.github/workflows/ci.yaml`, `release.yaml`, `docker/*/Dockerfile`, `distributed.py`, `publish.py`)** reuse validated `bootJar` and `installDist`/`distZip` outputs via `--target prebuilt` Docker stages (preserving source-build fallback for historical releases), make `:modsync-server:buildFrontend` a `@CacheableTask`, read the Gradle version from `gradle-wrapper.properties`, share the Trivy DB cache in `publish.py`, upload release assets concurrently, pin third-party actions by commit SHA, and enforce PR-only concurrency and job timeouts.
- **Pull-request SonarQube analysis (`.github/workflows/sonar-pull-request.yaml`, `scripts/ci/verify_sonar_run.py`)** now runs via `workflow_run` from `main` after `validate`, consuming validated `.class`, JaCoCo XML, JUnit XML, and LCOV artifacts with pinned standalone `sonar-scanner-cli` `8.5.0.16571` (`sonar.qualitygate.timeout=180`), reporting a `sonar-pull-request` commit status on the PR head SHA without executing PR build scripts in `sonar-trusted`.

## [0.15.0] - 2026-12-08

No API or database change, nothing to migrate.

### Changed

- **The administration UI is set in Roboto**, replacing the serif headings and the system sans stack, in both themes. Buttons, form labels and navigation use weight 500, section headings 600 and page titles 700. Hashes and code stay monospace.
- **The font is served by ModSync itself.** Two variable WOFF2 files (latin and latin-ext, Roboto 3.015, SIL OFL 1.1, see `frontend/src/styles/fonts/roboto/`) are built into the server jar and image; no page asks Google or any other host for a font.
- `/ui/media/*.woff2` and `/ui/media/*.txt` (the license) are public, because the sign-in page needs the font. The font files are cached for a year as immutable. The Content-Security-Policy is unchanged.
- A first visit downloads 43 kB more (latin; latin-ext adds 29 kB only on pages that use its characters). The initial JavaScript and CSS grew from 356.77 kB to 357.25 kB.

## [0.14.0] - 2026-12-07

Frontend only: no server, API or database change, nothing to migrate.

### Added

- **Every action that waits for the server now shows it.** The button disables, shows a spinner and says what it is doing ("Saving…", "Evaluating…", "Searching…", "Removing…", "Creating account…", "Signing in…", and so on) on the server, user-created, users, account, sign-in and sign-out pages. Only the button that was pressed is busy: row actions and unrelated buttons stay independent and usable.
- **A second click while a request runs sends nothing.** Rapid clicks produce one request.
- **A request that takes longer than 30 seconds fails** with "The server took too long to answer. Try again." and the button works again; before, it could wait forever. Failed requests are not retried because the commands change data.
- New shared pieces: `CommandState` / `CommandStates` (`core/api/command-state.ts`), the `msLoading` button directive, and Bootstrap's spinner styles. Playwright checks (`e2e/loading.spec.ts`) cover spinner, button size, one request for rapid clicks, recovery after an error and axe while pending, in Dark and AMOLED at 375 and 1440 px.

### Changed

- `runCommand` takes an optional `CommandState`; callers that do not pass one behave as before.
- The users list drops the answer of an older search when a newer one is sent (it already did so on the user-created list).
- The initial JavaScript and CSS grew from 352.57 kB to 356.77 kB (+4.2 kB). The 350 kB warning was already exceeded on `main`; the 500 kB limit is unchanged.
### Changed

- SonarQube now analyses pull requests instead of `main`: the `sonar` job is gone from the `validate` workflow, so a release no longer waits for the quality gate, and a new `sonar-pull-request` workflow scans same-repository, non-draft, non-Dependabot pull requests in the production project through the Community Branch Plugin. The scan runs in the `sonar-trusted` environment (pull request refs only, reviewer approval required) over the ephemeral `tag:ci-sonar` Tailscale identity, waits up to 900 s for the gate, and is covered by release-isolation tests (`scripts/repository/test_workflow_policy.py`)

### Documentation

- SonarQube notes now match the server: version 26.11, the gate's three conditions on new code, the Kotlin and Angular coverage, and the installed Community Branch Plugin, which has not been exercised.

## [0.13.0] - 2026-12-07

Upgrading from 0.12.0 runs one migration (the schema goes from 9 to 10); it only adds a nullable column. See `DATABASE.md` for the rollback.

### Added

- **Waiting reviews settle by themselves.** After an administrator classifies a file, the server evaluates its accepted snapshot again, so the other files of the same project no longer wait for the next snapshot; before, the approval was only used by the next evaluation. The same happens once at startup for every server whose newest attempt is waiting for review, and when a client report changes the files an instance installed itself (ModSync's own installs and unchanged reports do nothing) for a `TRUSTED_AUTO` server that is waiting for review. Requests for a server that is already queued are merged.
- **The server page says why a file is still open.** Files only a person can classify are counted as needing review; files Modrinth could not answer for, or whose snapshot has not been evaluated yet, are shown as waiting for automatic classification instead. Each evaluation stores which files it left open and why (`publication_history.unresolved`).

### Fixed

- An administrator's approval of one file of a project now decides the other files of that project in the same evaluation; before, the project decision was stored at the end of the evaluation and only used by the next one.

### Changed

- "Needs review" on the server page counts and filters only the files a person has to classify; it no longer includes files automatic publication is still settling.

## [0.12.0] - 2026-12-06

No migration. Only servers on the `TRUSTED_AUTO` policy change behaviour.

### Added

- **A file nobody classified is classified from evidence under `TRUSTED_AUTO`.** First from what Modrinth declares for its project (`client_side` and `server_side`: both required is `BOTH_REQUIRED`, client required is `CLIENT_REQUIRED`, client optional is `CLIENT_OPTIONAL`, client unsupported is `SERVER_ONLY`; an unknown side or a project supporting neither side decides nothing). Otherwise, from what clients installed: a file the server has that at least two, and half, of the compatible clients (same Minecraft version and loader, inventory at most a day old) installed on their own is `BOTH_REQUIRED`. Files ModSync installed itself are ignored, and a file missing from clients never changes a classification.
- The result is recorded as an automatic approval and remembered per project, so the next version of the mod inherits it without asking Modrinth or the clients again; an administrator's decision, or a decision already stored for the project, always wins.

### Changed

- A provider outage on such a file keeps the evaluation in the retry loop; a client observation never stands in for an answer that is only late.
- No AI request is made on any of these paths, and `REVIEW_UNKNOWN` and `MANUAL` behave as before.

## [0.11.0] - 2026-12-06

Upgrading from 0.10.3 runs one migration (the schema goes from 8 to 9); it only adds a table and columns and backfills them from existing approvals. See `DATABASE.md` for the rollback.

### Fixed

- **`TRUSTED_AUTO` no longer asks for a new approval when a mod is updated.** A server now remembers its classification per project (`project_classification`), so a new version of a project it already decided inherits that decision whatever its file name or hash and whether or not a manifest still lists the project. An administrator's approval of one file decides the whole project; before, only the latest published manifest was consulted.
- **One file that needs review no longer discards the approvals of the others.** The files that could be classified have their approvals recorded (in one transaction) even when another file stays unresolved; nothing is published until every file is judged, and the last valid manifest stays active.
- **A provider outage is retried even when another file needs review.** Before, a snapshot with one unavailable file and one file that needed review was recorded as `REVIEW_REQUIRED` and never retried.
- **A server-only update is remembered.** When the effective client requirements do not change (no new manifest revision), the validated files are now recorded in the knowledge base; before they were asked of Modrinth again on every evaluation.
- Automatic approvals no longer overwrite an approval an administrator recorded while the evaluation was running, and they are dropped when the evaluated snapshot is no longer the accepted one.

### Changed

- Approvals now record who made them (`classification_overrides.source`: `ADMIN`, `AUTO`, `USER_CREATED`). A snapshot with a file that needs review is reported with the reason of every file as before.

## [0.10.3] - 2026-12-06

Upgrading from 0.10.2 runs no database migration (the schema stays at 8).

### Fixed

- **Find on Modrinth** no longer fails with a 500 when Modrinth identifies the exact file but then answers an error status (such as 404) for its project. The lookup of the exact file is skipped and the search by mod id and file name runs as usual. A project that keeps failing with a 5xx already fell back to the search; both cases now have a test.
- `frontend/package-lock.json` listed `qified` as 0.10.2 (its `resolved` URL says 0.10.1) because the 0.10.2 version bump also rewrote that line. It is 0.10.1 again.
- The `User-Agent` sent to Modrinth by the server and by the client installer names the release version again (it still said 0.10.1 in 0.10.2).

## [0.10.2] - 2026-12-06

Upgrading from 0.10.1 runs no database migration (the schema stays at 8). Client-only changes; the server and agent behave as before.

### Added

- `modsync --version` and `-V` print the release version (they printed nothing). The version is generated by the build into the binary; it is not the protocol component version used for compatibility checks.

### Fixed

- **`setup` / `config set`**: a `--trust-server-id` that differs from what the server reports now says the identity does not match and to verify the UUID out of band; `config set` with an unknown key names the only supported key, `server-url`.
- **`instances add`** reports an invalid name, a missing directory and a symbolic link separately instead of `Failed requirement.`.
- **`sync plan --profile`** with an unknown profile says it was not found and points to `modsync personal list`.
- **`sync apply`** with a blocked plan (with or without `--dry-run`) says the plan is blocked and to resolve it and run `sync plan` again.
- **`sync cached`** with nothing cached says so and points to `sync plan`; **`sync rollback`** with no installation says there is nothing to roll back. The symlink and hash checks of rollback are unchanged.
- **`auto run --once`** with no enabled instance prints `No instance has automatic synchronization enabled` (exit code 0).
- **`auto run --interval-minutes`** outside 1..1440 is rejected with that range before any synchronization pass runs, instead of after the first one.

### Changed

- Version 0.10.2.

## [0.10.1] - 2026-12-06

Upgrading from 0.10.0 runs no database migration (the schema stays at 8).

### Fixed

- **Find on Modrinth** said "no likely project" for a file Modrinth knows when the jar's only mod id is not a name Modrinth searches by (KotlinLangForge declares `klf`). It now asks Modrinth for the exact file first and, when Modrinth knows it, shows that project as **Exact file on Modrinth** with a note to classify and approve it; **Ask Claude** is not offered then, and asking through the API answers without calling Claude. When the mod ids find nothing, it also searches by the file name.

### Changed

- Version 0.10.1.

## [0.10.0] - 2026-12-05

Upgrading from 0.9.0 runs no database migration (the schema stays at 8). The Claude advisor stays off until an API key is configured.

### Added

- Version 0.10.0.
- **Find on Modrinth** in the **Classify** form of a file that is neither Modrinth verified nor user-created: lists up to five likely projects for the server's loader and Minecraft version. They are hints and never identify or publish the file.
- Optional Claude advisor (off without an API key, Claude Haiku 5.5 unless `MODSYNC_AI_MODEL` names another model): **Ask Claude** compares those projects with the file and picks one or none. It sends the file name, mod ids and jar metadata to Anthropic, is billed, and is limited to 50 requests a day by default (failed requests count and are not retried, overlapping asks about the same file send one request, and a refused, cut-off or unreadable reply is logged with its reason; a pick missing from the listed projects is named with its own link). New `docker/server/compose.ai.yaml`, and the official `com.anthropic:anthropic-java` dependency.
- Documentation: backing up and restoring an external MariaDB, upgrading and rolling back a deployment, and why **Classify** alone does not publish a file Modrinth does not know.

### Changed

- The **Classify** form warns, for files not yet verified or registered as user-created, that classifying alone does not publish a file Modrinth does not know, and says what to do instead.

## [0.9.0] - 2026-12-05

Upgrading from 0.8.0 runs the additive migration V8; back up the database first.

### Added

- Version 0.9.0.
- Regression tests for the upgrade of a V6 database, the 503 and 409 answers of the manifest preview, and the refusal of a publication after a policy change.
- The server page marks files as `Modrinth verified` and approvals as `Auto-resolved`, and shows `Temporary failure` while the newest publication attempt could not reach Modrinth and no manifest was published since.
- Metrics on the Prometheus endpoint for publication outcomes, files by resolution result, identification time, registered user-created mods, and Modrinth requests, failures and cache use (see `docs/deployment/grafana.md`).
- A publication that stopped at `TEMPORARILY_UNAVAILABLE` is retried automatically on the same snapshot, after 5 minutes and then twice as long each time, up to once an hour. Nothing is retried during maintenance. A retry never replaces a manifest published since the failed attempt began, a retry that records nothing also waits longer each time, and only one retry pass is queued, ending at the first server that is still unavailable.
- Public mod knowledge base (migration V8): every publication remembers the exact files Modrinth verified and the classification they were published with. A verified file is not asked of Modrinth again, in automatic publication or manifest preview, so it also resolves during an outage. It starts empty and fills from the next publication.
- Shadow mode for classification inheritance: under `TRUSTED_AUTO` the publication history says what a file that lacks a classification would inherit from the knowledge base, or that the recorded classifications conflict. Nothing is applied, and a failed lookup only leaves the note out.

### Fixed

- Two administration UI tests only expected HTTP requests; they now assert what the screen shows afterwards. SonarQube reported both as blocker issues, which failed the quality gate on `main` and delayed the 0.8.0 pre-release.
- `docs/development/SONARQUBE.md` now says that a failed quality gate delays, but does not permanently block, the pre-release of that commit.

### Changed

- A Modrinth outage is no longer mistaken for an unknown mod. Rate limits, server errors and network failures are retried and then reported as temporary: the publication history records `TEMPORARILY_UNAVAILABLE` when that is the only problem, a manifest preview answers 503, and an exact file already published by hand is still carried over. A preview of a downloadable artifact Modrinth does not know now answers 409 instead of failing unhandled. Any other unusable answer leaves only the affected file unidentified, so it goes to review. A failure while reading one file's dependencies affects only that file; after an outage there, files needing another lookup are reported as temporary without asking again, and an interrupted lookup counts as temporary instead of unknown.
- Automatic publication and manifest preview identify all files in one batched pass instead of one request per file. The Modrinth client runs at most four requests at once, no longer waits while holding a lock, honours the reported rate limit and caches results per hash.

## [0.8.0] - 2026-12-03

### Added

- Administration screens for the user-created mods registry. A server's mod list shows which files are user-created and why one still needs attention, marks one file or several (after a confirmation) as your own, and removes a registration. A new "My mods" page searches, filters, sorts, edits, disables, enables and removes registrations, and the overview counts them. New API routes: `POST /ui/api/user-created-mods/bulk`, `GET /ui/api/user-created-mods/summary` and a `sort` parameter on the list; refusals now answer `{"code","message"}` with their reason. A registration that applies to every server is labelled so and says it before removal, and one bulk selection holds at most 100 files.
- Version 0.8.0.
- User-created mods registry. An administrator registers a file of a server's inventory as a personally developed mod, per server or global. It is matched by loader and mod id set, so rebuilds and renames keep matching, is never looked up on Modrinth, and under `TRUSTED_AUTO` publishes with the registration's classification as a manual artifact. `REVIEW_UNKNOWN` still requires approval of the exact file and `MANUAL` is unchanged. API under `/ui/api/user-created-mods`; database migration V7 adds two tables.

### Fixed

- The CI `integration` job no longer depends on Maven Central, which answered `429 Too Many Requests` to its uncached image builds. `scripts/integration/distributed.py` builds its disposable test images with `MAVEN_MIRROR_URL` pointing at Google's Maven Central mirror; Gradle dependency verification still checks every artifact. Published images, releases and normal builds are unchanged.
- The `tmpfs` value in the four compose files (`docker/{server,agent}/compose.yaml`, `scripts/deploy/{server,agent}/compose.yml`) is now quoted. Unquoted, YAML split it at the comma into a second mount path `mode=1777`, and Docker Compose v5.7.1 refused to create the container ("mount path must be absolute"). `scripts/check-architecture.py` now fails on an unquoted `tmpfs` list.

## [0.7.1] - 2026-12-01

### Changed

- Dependencies moved to the latest stable releases: Spring Boot 4.1.2 -> 4.2.0, Gradle 9.9.1 -> 9.9.3 (wrapper, bootstrap script, CI), Testcontainers 1.21.4 -> 2.0.5 (the explicit pin was dropped so the Spring Boot BOM manages it; integration tests now import `org.testcontainers.mariadb.MariaDBContainer`), BouncyCastle 1.86 -> 1.87, JLine 4.7.0 -> 4.7.1, Spotless 8.11.0 -> 8.12.0, Detekt 2.0.0-alpha.6 -> 2.0.0-alpha.7 (the latest available, an alpha line), MariaDB 11.4.13 -> 11.4.14 (compose files, tests, deployment scripts).
- Frontend: Angular 22.2 -> 22.3.0, Vitest and coverage 5.1.2, ESLint 10.16.0, angular-eslint 22.8.0, typescript-eslint 8.74.0. TypeScript 7 and jsdom 31 (majors) stay out.
- Container images moved from Debian/Ubuntu to Alpine 3.24 on the Java 25 LTS: runtime `eclipse-temurin:25.0.5.1_2-jre-alpine-3.24`, build `gradle:9.9.3-jdk25-alpine`, frontend build `node:24.23.0-alpine3.24`. The users are created with `addgroup`/`adduser` (uid/gid 10001 unchanged) and the OS packages are upgraded with `apk upgrade --no-cache`.
- Tomcat is pinned to 11.0.29 (`tomcat-embed-core`, `-el`, `-websocket`) because the Spring Boot 4.2.0 BOM still manages 11.0.27, which Grype reports with 2 critical and 6 high vulnerabilities fixed in 11.0.29. Remove the pin when the Boot BOM catches up. The scan is still not clean: CVE-2026-133325 (critical, Tomcat cluster TLS with a TLS-PSK key exchange) affects 11.0.29 and is fixed only in 11.0.30, which was not on Maven Central on 2026-12-01. ModSync does not configure Tomcat clustering.
- `server.tomcat.use-relative-redirects` is now explicitly `false`: Spring Boot 4.2 otherwise answers with a relative `Location` (`/ui/login`), which changed the documented behaviour of redirects built from the public address behind a proxy.
- `config/detekt/detekt.yml` disables `StringShouldBeRawString`, a purely stylistic rule that Detekt 2.0.0-alpha.7 added and that flagged 22 existing strings.
- `gradle/verification-metadata.xml` was regenerated from a clean Gradle cache (about 220 new component entries, including the `.module` files of the Spring BOMs); the old entries were kept.
- Version bumped 0.7.0 -> 0.7.1 (patch: no feature or persisted-format change; wire protocol 1 and the API contracts are unchanged).

### Not changed on purpose

- Kotlin stays on 2.4.21 (2.5 is only a release candidate) and GraalVM Native Build Tools stay on 0.11.5 (the 1.x line can only be validated by the release `native` jobs).
- The production bundle now exceeds the 350 kB warning budget by 51 bytes (350.05 kB) after the Angular 22.3 update; the 500 kB error budget is untouched.

## [0.7.0] - 2026-11-27

### Added

- The administration interface has a theme choice: **Valhalla Dark** (the default, unchanged look) and **AMOLED Black**, which paints the page, navigation and cards pure black with no background gradient or shadows. A selector appears in the header, on the sign-in page and under a new *Appearance* section on the Account page. The choice applies immediately without a reload, survives refreshes, sign-in, sign-out and OAuth redirects, and follows changes made in another browser tab. It is stored only in the browser (`localStorage`, key `modsync.theme`); no server call is made. A small same-origin script (`/ui/theme-init.js`) applies the saved theme before the first paint, so there is no flash of the wrong theme and the Content Security Policy is unchanged.
- Bootstrap 5.3 is the layout and component foundation of the interface, shipped as CSS only (no Bootstrap JavaScript, no new runtime dependency).
- Theme, accessibility and responsive tests: unit tests for the theme service, the init script and the selector (117 unit tests, up from 79), axe checks for every page in both themes, and a local real-browser suite (`npm run test:e2e`, Playwright) that checks horizontal overflow, colour contrast, CSP violations, theme persistence and touch targets at viewports from 320 px to 3440 px.

### Changed

- Every page now uses Bootstrap's mobile-first grid with a container strategy per page: data-heavy pages (servers, server details, users) use the full width and a four-column card grid on ultrawide screens; sign-in, account and forms are constrained to comfortable widths. The navigation is a sidebar from 992 px and a collapsible panel below it.
- The custom `.ms-*` styles were replaced by Bootstrap components and utilities (buttons, cards, grid, badges, alerts, form controls, placeholders, tables); only the stacked mobile table (`.ms-table-stack`) and the sidebar remain custom. The two component stylesheets were removed.
- Colours and tokens are defined once as a Sass map per theme; one mixin emits both the application tokens and Bootstrap's variables. Input and control outlines use a dedicated token that meets the 3:1 non-text contrast requirement.
- The production stylesheet grows from 4.4 kB to 77.5 kB (1.3 kB to 11.2 kB transferred) because Bootstrap is real CSS; the initial bundle is 348.7 kB, still below the 350 kB warning budget.
- Version bumped 0.6.5 -> 0.7.0 (minor: new theme and layout features; wire protocol 1, API contracts and persisted formats are unchanged).

### Fixed

- The interface no longer scrolls horizontally at 320 px wide: the header overflowed by 28 px on every page after sign-in.
- Link buttons (for example *New account* and the sign-in provider buttons) now honour the 44 px touch target and no longer show a link underline.
- The provider list on the Account page was an unstyled bullet list; it now matches the rest of the page.
- The Actions column header of the mods table now has an accessible name instead of an empty header.

### Removed

- The component stylesheets `shell.scss` and `login.scss` and the bespoke `.ms-button`, `.ms-card`, `.ms-grid`, `.ms-muted`, `.ms-badge`, `.ms-alert`, `.ms-form`, `.ms-field-error`, `.ms-toolbar`, `.ms-filter`, `.ms-check`, `.ms-skeleton`, `.ms-table` and `.ms-visually-hidden` rules.

## [0.6.5] - 2026-11-18

### Fixed
- Automatic publication no longer stalls on files Modrinth cannot identify. One unidentifiable jar (a private or `-local` build such as `immersive_aircraft`, `sethome`) made the whole snapshot `REVIEW_REQUIRED` on every evaluation, so no new revision was ever published and clients stayed `Sync pending` against a manifest older than the server's mods (revision 4 vs the updated jars). Such a file is now carried over unchanged when the latest manifest already lists its exact hash as a manual artifact (no download URL) with a classification other than `UNKNOWN`; under `REVIEW_UNKNOWN` it also needs an approval of that hash. A new unidentifiable file, or one classified `UNKNOWN`, still requires review.

### Changed
- A failed client command now says what is wrong and what to run next, instead of only `Command failed: NoSuchFileException; check arguments, connectivity and local state`: a missing configuration says to run `modsync setup` then `modsync login`, an unknown instance says how to list and add one, a server that cannot be reached names the connection error and `modsync config show`, and the client's own validation messages (for example `Invalid UUID string: x`, `Plan is blocked`) are shown. Exit codes are unchanged. A JSON decoding error, which can quote a local file, and any other exception are still reduced to a fixed sentence or the exception name, so no token, response body or file content is printed.
- Command usage shows real placeholders (`--instance=<instance>`, `--out=<output>`) instead of `<arg0>`, because the build now keeps parameter names (`-java-parameters`).

### Added
- Diagnostic logs: the server logs each automatic evaluation (snapshot, policy, scanned artifact count, latest revision), the reason every file needs review, the decision summary and every recorded outcome; the client logs each automatic pass outcome with the manifest revision, and the exception behind a failed pass instead of only its class name.
- Version bumped 0.6.4 -> 0.6.5 (patch; wire protocol 1 and persisted formats are unchanged).

## [0.6.4] - 2026-11-15

### Fixed
- Automatic synchronization reports an install refused because it would leave two files for the same mod as pending, with the mod and file names, instead of `Failed(reason=IllegalArgumentException)`. The pass no longer exits 1 or reports a FAILED sync for it; the refusal still changes nothing on disk.

## [0.6.3] - 2026-11-15

### Changed
- `modsync auto schedule --platform windows` now prints a `Register-ScheduledTask` command with the S4U logon type, so the scheduled run no longer flashes an empty console window (the old `schtasks /TR` form opened one every interval). Re-register the task to pick this up.
- The server page shows timestamps in local time to the second (not ISO text with microseconds) and writes policy, outcome, coverage status and classification names in sentence case (`Server only`, `Up to date`, `Unreviewed`). Values sent to the server are unchanged.
- The sign-in card sits a fixed distance from the top of the page instead of being centred, so the Google and GitHub buttons that arrive after the form no longer move it (layout shift).

## [0.6.2] - 2026-11-15

### Changed
- The administration session call (`GET /ui/api/session`, made on every page load) sends 1 database statement instead of 7, because it reads only the account's name and role in a single query instead of loading the full user detail with its device count inside a transaction. On a database host that answers slowly (the live one adds about 153 ms per exchange) this saves about 0.9 s on every page load. Results are unchanged, and a session whose account was deleted still answers 404. The user detail page keeps its device count.
- Version bumped 0.6.1 -> 0.6.2 (patch: performance of one administration call; wire protocol 1 and minimum component compatibility are unchanged).

## [0.6.1] - 2026-11-15

### Changed
- The administration server page sends 14 database statements instead of 49 and the users page 1 instead of 6, because the page now reads in one read-only transaction, looks the server up by id and loads the manifest once. On a database host that answers slowly (the live one adds about 153 ms per exchange) the server page drops from about 7.5 s to about 2.1 s. Results are unchanged. A statement budget test per endpoint guards against regressions. The session and overview calls are unchanged.
- Version bumped 0.6.0 -> 0.6.1 (patch: performance of two administration calls and documentation; wire protocol 1 and minimum component compatibility are unchanged).

### Documentation
- Deployment docs cover a reverse proxy on another machine: bind `MODSYNC_BIND_ADDRESS` to the single LAN or Tailscale address the proxy reaches (never `0.0.0.0`), restrict port 8080, and define the variable once in `.env` because Compose uses the last duplicate line. `docs/USAGE.md` troubleshooting gained the `502 Bad Gateway` after a recreate row.
- `docs/review/WEB_UI_UX_AUDIT.md` records the live re-test after 0.6.0: the redirect, SSO callback, cookie and HSTS findings are fixed on the deployment once forwarded headers were honoured.

## [0.6.0] - 2026-11-15

### Added
- Server page: the Server mods table has a file-name filter, a **Needs review** toggle, paging of 25 and a live match count, and the Latest manifest section is collapsed by default. On the same data the page is about 2,800 px tall instead of 11,700.
- Users page: the search, role, status and page are kept in the URL, the count reads "1 account" / "N accounts" in a live region, and the filter fields have an id and name.
- Start-up diagnostics: the server logs one `WARN` the first time a request carries `X-Forwarded-Proto` while `MODSYNC_FORWARD_HEADERS` is not set.
- `MODSYNC_COMPRESSION` (default `true`) compresses the UI text files and JSON; set it to `false` when the reverse proxy already compresses. The fingerprinted UI files (`main-*.js`, `chunk-*.js`, `styles-*.css`) are cached for a year as immutable.
- Both security chains send `Referrer-Policy: same-origin` and a `Permissions-Policy` that turns off camera, microphone and geolocation. The `XSRF-TOKEN` cookie is `SameSite=Lax`, and the UI shell asks search engines not to index it.

### Fixed
- A signed-in account without the ADMIN role is sent to `/ui/login?denied` with a message instead of a raw 403 page, a login form with a stale CSRF token is sent to `/ui/login?csrf`, and the bare host and `/favicon.ico` redirect to the dashboard instead of answering 401. The `/ui/api/*` calls keep their plain 403 and 401.
- Closing the Classify form returns focus to the row's **Classify** button, **Disable account** and **End sessions and tokens** ask for confirmation before anything is sent, sign-in failures are announced as alerts, the login card is centred without a scrollbar, and the server list no longer shows a stray bullet.

### Changed
- Version bumped 0.5.2 -> 0.6.0 (minor: new UI features; wire protocol 1 and minimum component compatibility are unchanged).

### Documentation
- `docs/review/WEB_UI_UX_AUDIT.md` records the real-browser audit of the live administration UI with 22 findings, their evidence and the remediation status. Not addressed in this release: the server page API takes about 7.5 s on the live deployment (cause not yet profiled), HTTP/2 at the reverse proxy, the layout shift when the single sign-on buttons appear (F-08) and readable timestamps and enum labels (F-20).
- `DOCKER.md`, `docs/deployment/README.md` and `SECURITY.md` describe `MODSYNC_COMPRESSION`, asset caching and the new response headers; `docs/security/SSO_SETUP.md` mentions the start-up warning; `docs/USAGE.md` troubleshooting gained the denied and stale-page sign-in messages.

## [0.5.2] - 2026-11-15

### Fixed
- Clicking **Classify** on the server page appeared to do nothing on long mod lists: the form opened at the top of the section, far from the clicked row. The form now scrolls into view and focuses the reason field.
- Signing in behind a TLS reverse proxy could appear to do nothing. Without `MODSYNC_FORWARD_HEADERS` the server builds redirects from its own plain-HTTP connection, so the post-login redirect pointed at `http://<host>/ui`, which does not carry the `Secure` session cookie; opening `https://<host>/ui` by hand worked. Tests now prove that `MODSYNC_FORWARD_HEADERS=framework` makes redirects use the public `https` address and that the headers are ignored by default. The setting was already documented for single sign-on; the docs now list this symptom explicitly.

### Changed
- Version bumped 0.5.1 -> 0.5.2 (patch: bug fixes and documentation; wire protocol 1 and minimum component compatibility are unchanged).

### Documentation
- `docs/security/SSO_SETUP.md`, `DOCKER.md` and `docs/deployment/README.md` state that password sign-in, not only SSO, needs `MODSYNC_FORWARD_HEADERS=framework` behind a TLS proxy, with the symptom and a one-line check. `MEMORY.md` records the diagnosis. `docs/USAGE.md` troubleshooting gained rows for a failed automatic sync caused by older pinned mod versions, the Classify and login symptoms, and replacing `modsync.exe` or the TUI folder on Windows; `RELEASES.md` explains how to remove abandoned draft releases.

## [0.5.1] - 2026-11-14

### Fixed
- Six frontend tests only matched their HTTP requests and had no assertion, which failed the SonarQube quality gate on `main` (`new_violations`, rule `typescript:S2699`). They now assert the request method or body. No rule was suppressed.

### Changed
- The Angular pages share one `runCommand` helper (`frontend/src/app/core/api/run-command.ts`) instead of three copies of the same command/notice/error code, which removes the only duplicated block SonarQube reported on new code. Behaviour is unchanged; the helper has its own tests (45 frontend tests, 95% line coverage).
- Deprecated build API uses were replaced: `tasks.register<Exec>(...)` for the frontend tasks, `project(path)` for the Dokka aggregation dependency and `isUnprocessableContent` in a server test. The compiler reports no warnings. The remaining Gradle deprecation notices come from third-party plugins when they are applied.
- The `sonar` CI job runs `test jacocoTestReport sonar` instead of `check`, because SonarQube reads only the JaCoCo reports and the compiled classes and `validate` already runs the lint, Dokka and boundary checks. It also logs per-sensor timings (`--info`). Measured on the first `main` run after 0.5.0, the repeated build was about 3 of 17 minutes and the `:sonar` task itself (analysis and quality-gate wait) 13.6 minutes, so this is a first, small reduction.
- Release retention is one development prerelease per application version. The reconciler no longer builds a commit when a later commit of the same version already has a verified release (`superseded` in its report), and `scripts/release/prune.py` (dry run by default, `--apply` to delete) removes the older published releases and their tags without ever touching drafts or the last complete release of a version. See `RELEASES.md`.
- Version bumped 0.5.0 -> 0.5.1 (patch: tests, refactoring and CI only; wire protocol 1 and minimum component compatibility are unchanged), including `frontend/package.json`.

### Documentation
- `MEMORY.md` records the quality-gate failure and fix, the published 0.5.0 prereleases and the measured CI timings; `docs/development/FRONTEND.md` and `docs/development/SONARQUBE.md` describe the shared helper, the test count and the `sonar` job.

## [0.5.0] - 2026-11-14

### Added
- Angular administration interface (`frontend/`, Angular 22, standalone components, signals, `OnPush`, lazy routes, typed forms) served by the server under `/ui` and packaged inside `modsync-server.jar`. It covers sign-in, the server overview, server details (publication policy, re-evaluation, history, client coverage, mod classification, latest manifest) and user management (search and filter, create, disable and enable, password reset, session and device revocation). Layout is responsive: top bar and navigation drawer on narrow screens, sidebar on wide ones, tables stacked into cards, 44 px touch targets, `prefers-reduced-motion` honoured. Original Norse-inspired design tokens live in `frontend/src/styles/_tokens.scss`.
- JSON administration API under `/ui/api` over the existing services (`ui.api.UiApiController`), documented in `docs/architecture/API.md`; it is separate from the unchanged `/api/v1` client/agent contract.
- Google (OpenID Connect) and GitHub (OAuth2) sign-in, enabled per provider only when `GOOGLE_CLIENT_ID` / `GITHUB_CLIENT_ID` are set. Accounts are linked by the provider's immutable subject (never by e-mail) from the new Account page; nothing is auto-created and no role is ever granted by a provider. Migration `V6__external_identities.sql`.
- `docker/server/compose.sso.yaml` (optional override) and entrypoint support for `GOOGLE_CLIENT_SECRET_FILE` / `GITHUB_CLIENT_SECRET_FILE`, so provider secrets stay in files; `MODSYNC_FORWARD_HEADERS` for deployments behind a reverse proxy.
- `docs/security/SSO_SETUP.md`: step-by-step Google and GitHub setup, Docker and reverse-proxy configuration, account linking, local development, production checklist, troubleshooting matrix and credential rotation. Provider steps were checked against the official documentation on 2026-11-14.
- `docs/development/FRONTEND.md`, a Markdown link checker (`scripts/docs/check_links.py`, run in CI) and a `frontend` CI job (lint and unit tests, 43 tests, 94% line coverage).
- Unit and integration tests for the JSON API, the single sign-on mapping rules, provider session revocation and the authorization request sent to each provider.

### Changed
- The administration UI is no longer rendered by Thymeleaf; the `spring-boot-starter-thymeleaf` dependency, the templates and the HTML controllers were removed. The sign-in page is now `/ui/login` and `/login` redirects to it; form logins that fail return to `/ui/login?error`.
- Content-Security-Policy now allows scripts from the server's own origin and inline **styles** (Angular injects component styles at runtime); inline scripts remain forbidden.
- CSRF tokens are issued in the `XSRF-TOKEN` cookie and echoed in `X-XSRF-TOKEN` (no HTML rendering of the token); no anonymous session exists before sign-in.
- Docker image build compiles the frontend in a Node stage; CI and release workflows set up Node. SonarQube analyses the Angular code through LCOV (`sonar.javascript.lcov.reportPaths`); the Gradle build cache is enabled.
- `scripts/openapi.py` checks only `/api/v1` routes; the `/ui/api` routes are documented in `docs/architecture/API.md`.
- Version bumped 0.4.7 -> 0.5.0 (minor; wire protocol 1 and minimum component compatibility are unchanged), including `frontend/package.json`.

### Fixed
- The shared validation error mapping failed with a 500 for requests served outside the API chain (no correlation id); it now answers 400.

### Security
- Provider sign-in uses the authorization-code flow with `state`, PKCE (S256) for both providers and an OIDC `nonce` for Google; the callback paths are served by the session chain and cannot reach the stateless API chain (covered by tests). Disabled accounts are refused, and sessions created through a provider are expired together with password sessions when an account is disabled or its password reset.
- Session cookie `SameSite` is `Lax` instead of `Strict`, required for the cross-site return from the provider; CSRF tokens protect every write.

### Documentation
- Added `docs/security/SSO_SETUP.md` and `docs/development/FRONTEND.md`; updated `SECURITY.md`, `ARCHITECTURE.md`, `DATABASE.md`, `DOCKER.md`, `README.md`, `docs/USAGE.md`, `docs/architecture/API.md`, `docs/deployment/README.md`, `docs/development/SONARQUBE.md` and `.github/copilot-instructions.md`.

### Breaking Changes
- Server-rendered pages and their form posts (`/ui/servers/{id}/...`, `/ui/users/...`) no longer exist; use the Angular interface or `/ui/api`. Bookmarks to `/login` are redirected to `/ui/login`.
- Deployments that terminate TLS in a proxy and want provider sign-in must set `MODSYNC_FORWARD_HEADERS=framework`; clients and agents need no change.

## [0.4.7] - 2026-11-14

### Fixed
- `modsync interactive` failed with `InvalidPathException` on Windows and launched a non-existent main class. The class path wildcard is now built as a plain string (`*` is illegal in a Windows `Path`) and the child JVM starts `de.alexandermora.modsync.client.tui.InteractiveKt`; `interactiveCommand` is covered by tests, including a guard that keeps the class name equal to the `mainClass` of `modsync-client-tui`. The child JVM also passes `--enable-native-access=ALL-UNNAMED` to silence the JLine restricted-method warning on Java 25.

### Changed
- Release reconciliation (`reconcile.yaml`) now starts from the `validate` workflow (`workflow_run`) and only when it succeeded, including the SonarQube quality gate, instead of from the push itself. Hourly and manual runs first require a successful `validate` run for the tip of `main`.
- `gradle.properties` enables `org.gradle.tooling.parallel=true` (parallel IDE sync, Gradle 9.4+).
- `modsync-client-tui` gained its first unit tests: the prompt loop is extracted into `runSession` (behavior unchanged) and covered for the banner, `quit`, end of input, Ctrl+C, blank lines, quoted arguments and failing commands.
- Version bumped 0.4.6 -> 0.4.7 (patch; wire protocol 1 and minimum component compatibility are unchanged). Updated in the same files as the previous bump.

## [0.4.6] - 2026-11-14

### Fixed
- The reconciler kept dispatching releases that can never be published. Re-running the releases of `7c29453` and `cd6c32d` after the Gradle fix got through `validate`, `integration` and all three `native` jobs and then failed in `publish` with `Resource not accessible by integration (HTTP 403)` when the permission probe created a temporary branch at the old commit. A throwaway experiment (a pull request workflow using the same `GITHUB_TOKEN`, closed and deleted afterwards) showed that creating a branch **or a tag** succeeds at the tip of `main` and is refused at both historical commits. The reconciler now skips commits whose `.github/workflows` tree differs from the tip's (`unpublishable()`), reports them as `unpublishable` in its log and excludes them from `remaining`, so they are no longer retried with exponential backoff forever. The head commit is unaffected (it always matches itself), and a commit that is already released is never checked.

### Changed
- Version bumped 0.4.5 -> 0.4.6 (patch: release tooling only; wire protocol 1 and minimum component compatibility are unchanged). Updated in the same files as the previous bump.

## [0.4.5] - 2026-11-14

### Changed
- Dependencies updated to the latest stable releases: `kotlinx-serialization-json` 1.9.0 -> 1.13.0, JLine 3.30.6 -> 4.7.0 (TUI), TOML parser `tomlj` 1.1.1 -> 2.2.0 (scanner), MariaDB JDBC driver 3.5.6 -> 4.0.0, Testcontainers 1.21.3 -> 1.21.4, `kotlin-logging-jvm` 8.0.6 -> 8.0.7, `slf4j-simple` 2.0.17 -> 2.0.20, SonarScanner for Gradle 7.5.0.8588 -> 7.6.0.18749. Kotlin 2.4.21, Spring Boot 4.1.2, Spotless 8.11.0, Dokka 2.3.0, JUnit 6.1.3, picocli 4.7.7 and Detekt 2.0.0-alpha.6 were already the latest stable (or latest published) releases. `gradle/libs.versions.toml` (not referenced by any build file) was brought in line with the versions actually used.
- Container images: `eclipse-temurin` 25.0.1_8 -> 25.0.5_8 (`jre-noble`, both Dockerfiles) and `mariadb` 11.4.10 -> 11.4.13 (compose files, integration fixture, Testcontainers tests, docs).
- GitHub Actions: `actions/checkout` v4 -> v7, `actions/setup-java` v4 -> v6, `gradle/actions/setup-gradle` v4 -> v6, `actions/upload-artifact` v4 -> v7, `actions/download-artifact` v4 -> v8, `docker/login-action`, `docker/setup-buildx-action` and `docker/setup-qemu-action` v3 -> v4. The breaking changes of these majors are the Node 24 runtime (provided by GitHub-hosted runners), removal of deprecated inputs the workflows do not use, and stricter artifact digest checks; the Node 20 deprecation warnings in the release logs should disappear.
- `gradle/verification-metadata.xml` gains 32 artifacts for the new versions; each checksum was verified against the companion checksums published next to the artifact on Maven Central or the Gradle plugin portal. Entries of the previous versions are kept (they are still needed to build older sources).
- Not updated on purpose: GraalVM Native Build Tools 0.11.5 -> 1.1.18 (a major step that can only be validated by the release `native` builds on three platforms) and Testcontainers 1.x -> 2.x (new artifact names and API).
- Version bumped 0.4.4 -> 0.4.5 (patch: dependency and tooling updates only; wire protocol 1 and minimum component compatibility are unchanged). Updated in the same files as the previous bump.

## [0.4.4] - 2026-11-14

### Fixed
- Releases of historical `main` commits (`7c29453`, `cd6c32d`) failed after the Gradle 9.9.1 upgrade: `validate` and all three `native` jobs stopped on dependency verification (`kotlin-dsl` plugin 6.7.13 and `kotlin-stdlib-common-2.4.21.module`). `release.yaml` is always the version from `main`, but it builds the old source, whose `gradle/verification-metadata.xml` only knows the plugins of the Gradle it was written for (9.8.2). The `version` job now reads the Gradle version from the checked-out source's `gradle/wrapper/gradle-wrapper.properties` (strictly validated) and `validate` and `native` pass it to `setup-gradle`, so every commit is built with its own pinned Gradle while `main` keeps using the current one.

### Changed
- Version bumped 0.4.3 -> 0.4.4 (patch: release workflow fix only; wire protocol 1 and minimum component compatibility are unchanged). Updated in the same files as the previous bump.

## [0.4.3] - 2026-11-14

### Changed
- Pipeline speed. A release took about 72 minutes, 53 of them in `publish`: the Gradle build stage of the server and agent Dockerfiles ran once per target platform, and the linux/arm64 copy compiled under QEMU emulation (27 min for the server image, about 23 min for the agent). Both Dockerfiles now pin the build stage to `--platform=$BUILDPLATFORM`, so the platform-independent JVM artifact is built once natively; a local multi-arch build of the agent image takes 171 s and the arm64 image starts correctly.
- `release.yaml` is a job graph instead of one long chain: a fast `version` job validates the SHA and derives the version, then `validate`, `integration` (the distributed TLS fixture, previously the last step of `validate`) and the three `native` builds run in parallel, and `publish` needs all of them. No gate was removed.
- `ci.yaml` runs the distributed fixture as its own `integration` job beside `validate`, and the Sonar job no longer waits for `validate` (it still never runs for pull requests).
- Gradle upgraded from 9.8.2 to 9.9.1 (latest stable) in the bootstrap, wrapper properties, workflows and Dockerfiles. Gradle 9.9.1 embeds `kotlin-dsl` 6.7.13 and Kotlin 2.4.21 build-logic plugins, so `gradle/verification-metadata.xml` gains nine artifacts and the three `kotlin-dsl` entries move from 6.7.6; every new checksum was cross-checked against Maven Central companion checksums or the plugin portal's content-addressed URLs.
- Version bumped 0.4.2 -> 0.4.3 (patch: build and delivery tooling only; wire protocol 1 and minimum component compatibility are unchanged). Updated in the same files as the previous bump.

## [0.4.2] - 2026-11-14

### Fixed
- Release runs for historical `main` commits (for example `cd6c32d`, `7c29453`) built and tested successfully, then failed in `publish` with `Release version does not identify source commit`. `validate` derives the version from the checked-out historical source (`v0.3.2-dev...`), while `publish` deliberately runs the current publication tooling and compared the whole string with its own `v0.4.1-dev...`, so every version bump made all unreleased older commits unpublishable and the hourly reconciler kept retrying them. `publish.py` now compares only the commit-identifying `<UTC stamp>.<full sha>` suffix and still requires a well-formed `v<X.Y.Z>-dev.<14 digits>.<40 hex>` tag; a different SHA, timestamp or malformed tag is still rejected.

- The release reconciler retried `d9f75f5` every 6 hours forever (21 failed runs on three runners each). Its native build can never pass because Gradle dependency verification lacks the `graalvm-reachability-metadata` checksum, which was only added by the next commit. `RELEASE_FLOOR` now starts at `7c29453`.
- A commit that keeps failing is no longer retried at a fixed 6 hour interval: the cooldown doubles for each failed or timed-out attempt (6h, 12h, 24h, ...) up to 7 days. Cancelled runs do not count, and the reported `failed` list is unchanged.

### Changed
- Trivy is pinned to the latest release, v0.76.2 (previously the `trivy-action` default v0.70.0 for the source scan and `aquasec/trivy:0.67.2` for the image scan) in `ci.yaml`, `release.yaml` and `scripts/release/publish.py`. `aquasecurity/trivy-action` was already at its latest release, v0.36.0, pinned by commit SHA.
- Version bumped 0.4.1 -> 0.4.2 (patch: release tooling fix only; wire protocol 1 and minimum component compatibility are unchanged). Updated in `build.gradle.kts`, both Dockerfiles, `scripts/openapi.py` (and the regenerated `docs/architecture/openapi.json`), `scripts/release/reconcile.py` and its test, the User-Agent strings (`Installer.kt`, `Modrinth.kt` and their tests), `RELEASES.md`, `docs/deployment/README.md` and `docs/GUIDE.md`.

## [0.4.1] - 2026-11-14

### Fixed
- Activating ModSync on a client could leave several versions of the same mod installed. The planner matched installed files to manifest artifacts by file name only, so an older jar with a different file name was skipped ("Preserve unmanaged") and the new version was installed next to it; automatic synchronization then reported `UpToDate` because a plan of `SKIP` operations has no changes, and an unchanged manifest revision skipped scanning entirely. Mods are now identified by the mod ids declared in their metadata.

### Added
- `ModVersion` / `VersionRange` (domain): Minecraft-mod-aware version ordering (numeric segments, `1.21.1-3.2.0` prefixes, `alpha`/`beta`/`rc`/`patch` qualifiers, build metadata ignored) and Maven-style ranges. Ordering that cannot be established is `INCOMPARABLE` and becomes a conflict, never a guess.
- `ModInfo` (id, version, Minecraft and loader ranges) on `ModEntry.mods` and `Artifact.mods`. The scanner reads them from `neoforge.mods.toml`, `mods.toml` and `fabric.mod.json` and resolves `${file.jarVersion}` from `MANIFEST.MF`; the server copies the scanned mods onto published artifacts. Both fields are additive; manifests published earlier simply carry no identity.
- `OperationKind.QUARANTINE_DUPLICATE` and `SyncPlan.approvedRemovals`; `modsync sync plan --approve-removal FILE` (repeatable) approves moving an unmanaged older duplicate to a recoverable backup. The plan explains the kept version, the older file and whether approval is required.
- `modsync sync verify` fails and lists `DUPLICATE mod <id> is provided by ...` when several installed files provide the same mod.

### Changed
- Older duplicates owned by ModSync are removed with the existing journal, backup and rollback; unmanaged ones require approval and are never removed by automatic synchronization. A newer installed version than the one the server pins is a `CONFLICT` (no silent downgrade). Duplicates without a manifest pin keep the highest version that verifiably supports the instance's Minecraft/NeoForge version, otherwise they are conflicts. Multi-mod jars, missing versions and unknown version formats are always conflicts.
- `Installer.apply` inspects the downloaded jars and refuses, before changing any file, an installation that would leave two files for the same mod id, whatever the manifest says.
- Automatic synchronization stores a cheap fingerprint of the mods folder (names, sizes, modification times) and rescans when it changes, even at an unchanged manifest revision; settings without a fingerprint force one full pass. A pass reports `Pending` (inventory activity `SYNC_PENDING`) naming the blocking files instead of `UpToDate` while duplicates remain.
- Version bumped 0.4.0 -> 0.4.1 (patch: bug fix with additive fields and one additive CLI option; wire protocol 1 and minimum component compatibility are unchanged). Updated in `build.gradle.kts`, both Dockerfiles, `scripts/openapi.py` with the regenerated `docs/architecture/openapi.json`, `scripts/release/reconcile.py` and its test, the `User-Agent` strings of `Modrinth` and `Installer` with their tests, and the version examples in `RELEASES.md`, `docs/deployment/README.md` and `docs/GUIDE.md`.

## [0.4.0] - 2026-11-13

### Added
- Administrator user management at `/ui/users`: paged search and filtering, user creation (CLIENT role), disable/enable, password reset, session revocation and permanent device revocation, with flash feedback, a shared layout fragment, a skip link and focus/alert styles. Logic lives in `users.UserManagementService`; `UserManagementController` only renders and binds explicit parameters.
- `users.enabled` column (Flyway `V5__user_status.sql`, additive, existing accounts stay enabled). Disabled accounts are refused by API login, refresh, bearer authentication and the dashboard login with the same response as a wrong password.
- `auth.AccountPolicy` (shared username/password rules and role constants) and `common.MaintenanceMode` (shared maintenance switch used by the dashboard and user management).
- Dashboard sessions are tracked in a `SessionRegistry`, so disabling an account or resetting its password expires its live sessions; expired sessions are sent to `/login?expired`.
- Audit actions `user-disabled`, `user-enabled`, `user-password-reset`, `user-sessions-revoked`, `user-devices-revoked`.

### Changed
- Dashboard session cookies are now `HttpOnly`, `SameSite=Strict` and `Secure` by default with a 30 minute timeout. Plain-HTTP setups must set `MODSYNC_SESSION_COOKIE_SECURE=false`.
- `overview.html` and `server.html` use the shared header fragment; the "All servers" back link is replaced by the main navigation.
- Version bumped 0.3.2 -> 0.4.0 (minor: new user-facing feature, one additive migration and a session-cookie default change; wire protocol 1 and minimum component compatibility 0.2.0 are unchanged). Updated in `build.gradle.kts`, both Dockerfiles, `scripts/openapi.py` with the regenerated `docs/architecture/openapi.json`, `scripts/release/reconcile.py` and its test, the `User-Agent` strings of `Modrinth` and `Installer` with their tests, and the version examples in `RELEASES.md`, `docs/deployment/README.md` and `docs/GUIDE.md`.

### Fixed
- `UserManagementIntegrationTest.listSearchesFiltersAndPages` was nondeterministic: it disabled users whose random username suffix ended in `0`, so about 17% of runs disabled nobody and failed the disabled-filter assertion. It now disables exactly three users deterministically and asserts the exact count. The flake failed the post-merge `validate` (Sonar) job and the dev-release validation of `cd6c32d` on `main`.

## [0.3.2] - 2026-11-07

### Changed
- KDoc unified on the `AutoSync.kt` style across all main sources: third-person summary, optional detail paragraph, then `@param`/`@return`/`@property` tags, including private functions. REST controllers (endpoint purpose, required role, parameters, returned DTO), Spring configuration and security classes are now documented. Comments only; no behavior change.
- Release version, tag prefix (`v0.3.2-dev.`), Docker defaults and OpenAPI `info.version` bumped to 0.3.2. Wire protocol 1 and minimum component compatibility are unchanged.

### Added
- KDoc style convention in `docs/development/CODE_QUALITY.md`.
- Unit tests for server services and helpers (`SupportTest`, `CredentialServiceTest`, `AuditServiceTest`, `AuthServiceTest`, `AgentServiceTest`, `InventoryServiceTest`, `ManifestServiceTest`, `ProfileServiceTest`, `CatalogServiceTest`), `ModrinthTest` and `FixturesTest`.

### Fixed
- IntelliJ Build/Rebuild no longer fails with `Dependency verification failed for org.apache.groovy:groovy:4.0.33` or `groovy-ant`/`groovy-bom` 4.0.33: IDEs resolve the Groovy bundled with Gradle 9.8.2 from the distribution `lib/` ("Gradle Libs"), and the set of modules varies, so `org.apache.groovy` at version 4.0.33 is trusted in `gradle/verification-metadata.xml` (other Groovy versions stay checksum-verified; documented in `docs/development/CODE_QUALITY.md`).
- Sonar new-code coverage: the bumped `User-Agent` lines in `Modrinth` and `Installer.download` are now exercised by tests (`ModrinthTest` against a local HTTP server, and `InstallerFailureTest` with an injectable HTTP client: `Installer` takes an optional `newHttp` factory, default behavior unchanged).
- Detekt baselines refreshed: entries for now-documented declarations removed; remaining findings re-keyed after reformatting.

## [0.3.1] - 2026-11-06

### Changed
- Release version, tag prefix (`v0.3.1-dev.`), Docker defaults, User-Agent and OpenAPI `info.version` bumped to 0.3.1. Wire protocol 1 and minimum component compatibility are unchanged.
- Shared Gradle configuration moved from the root `subprojects { apply(plugin = …) }` block into the `modsync.conventions` precompiled script plugin in the new `build-logic` included build; modules apply it with `id("modsync.conventions")`. This removes the deprecated `apply` plugin syntax warnings; the script uses imports and typed accessors for readability. Plugin versions now live in `build-logic/build.gradle.kts`, and dependency verification metadata and locks were refreshed.
- Line endings are enforced as LF (`.gitattributes` `* text=auto eol=lf`, `.editorconfig` `end_of_line = lf`).
- Diagnostics in the agent and client CLI (failure messages, agent scan-cycle status) and the server's loggers now use Kotlin Logging (`io.github.oshai:kotlin-logging-jvm` 8.0.6; `slf4j-simple` writes to stderr for the CLIs). Command results printed to stdout are unchanged.
- Catch-all `try/catch` blocks in the client (`AutoSync`, `Client`, `Installer`) and server (`ProfileService`, `AutoPublicationService`) now use `runCatching`; behavior is unchanged except that `runCatching` also catches `Error`s. `try/finally` blocks and selective catches are kept.

### Fixed
- IDE imports no longer fail dependency verification: source, javadoc and Gradle-source archives are trusted in `gradle/verification-metadata.xml`; all jars, poms and modules stay checksum-verified.
- Native builds no longer fail dependency verification for `graalvm-reachability-metadata-0.11.5-repository.zip`.
- Release reconciliation only dispatches commits from `d9f75f5` onward (older commits cannot build the current release pipeline) and recognizes any `vX.Y.Z-dev.` tag as released.
- Docker images upgrade `apt`/`libapt-pkg6.0t64` so the Trivy release scan no longer fails on CVE-2026-109518.

## [0.3.0] - 2026-11-06

### Added
- Client inventory: `POST /api/v1/client/inventory` stores a per-instance, revisioned and idempotent inventory (hashes, file names only, recognized Modrinth ids, managed ownership, applied revision, sync policy, activity, selected personal profile) in `client_instance_inventory` / `client_instance_mods` (migrations V2 and V4).
- Coverage matrix: `GET /api/v1/admin/servers/{id}/coverage` compares exact SHA-512 hashes and reports `UP_TO_DATE`, `MISSING_MODS`, `WRONG_VERSION`, `INCOMPATIBLE`, `SYNC_PENDING`, `SYNCING`, `PENDING_GAME_EXIT`, `SYNC_FAILED`, `OFFLINE`, `INVENTORY_STALE` and `UNKNOWN` with two queries per server.
- Automatic manifest publication per server (`MANUAL`, `REVIEW_UNKNOWN`, `TRUSTED_AUTO`) evaluated after each snapshot commit, with publication history, no duplicate revisions when client requirements are unchanged, `PUT /api/v1/admin/servers/{id}/publication-policy` and `GET /api/v1/admin/servers/{id}/publications` (migration V3).
- Client `modsync auto enable|disable|status|run|schedule`: opt-in per instance, install/update/managed-removal policies, deferral while Minecraft runs, personal-profile support, bounded jitter/backoff, systemd and Task Scheduler templates; reuses the existing resolver, installer, journal and rollback.
- Thymeleaf administration dashboard at `/ui` (server overview, inventory, manifest, coverage, publication history, policy and classification forms) with a separate session, CSRF and CSP protected filter chain.
- Quality tooling: JaCoCo, SonarScanner for Gradle, Detekt 2.0.0-alpha.6 (legacy baseline), Spotless/ktlint (changed files), Dokka with `failOnWarning`, Gradle dependency verification, and a SonarQube CI job that reaches the tailnet through the Tailscale GitHub Action.
- Distributed fixture stage covering automatic publication, Host C installation into the right instance and Host B coverage.

### Changed
- Docker images and workflows use Gradle 9.8.2 (matches the repository bootstrap and dependency checksums); shell scripts are forced to LF through `.gitattributes`.
- Release and commit validation also run Detekt, Spotless and Dokka.
- Release version, tag prefix (`v0.3.0-dev.`), Docker defaults and OpenAPI `info.version` bumped to 0.3.0. Minimum component compatibility stays 0.2.0; wire protocol 1 is unchanged.

### Fixed
- The API filter chain no longer re-authorizes error dispatches, so clients receive the real 404, 409 and 426 statuses instead of 401.
- Added `gradle/verification-metadata.xml`, resolving SonarQube finding `kotlin:S6474`.

### Documentation
- New `docs/development/` guides (code quality, SonarQube, Kotlin) and updates to README, ARCHITECTURE, DISTRIBUTED_ARCHITECTURE, DATABASE, DOCKER, SECURITY, API, USAGE, RELEASES, CLIENT_PERFORMANCE and MEMORY.
## [0.2.1] - 2026-11-02

### Changed
- Fixed all compiler warnings (redundant `!!` in tests).
- Use Kotlin multi-dollar string interpolation (`$$"..."`) for picocli/Spring placeholders instead of escaped `\$`.
- Release version, tag prefix (`v0.2.1-dev.`), Docker defaults and OpenAPI `info.version` bumped to 0.2.1. Minimum component compatibility stays 0.2.0.

## [0.2.0] - 2026-11-02

### Changed
- **Breaking (components):** the server now requires `X-ModSync-Version` >= `0.2.0`; older clients and agents receive HTTP 426. Wire protocol (1) and `/api/v1` routes are unchanged.
- Renamed the base package `net.modsync` to `de.alexandermora.modsync` in all modules, Gradle group, native-image resources, scripts and docs.
- Gave each module its own root package (`de.alexandermora.modsync.<module>`).
- Split the server god-classes (`Controllers.kt`, `Store.kt`, `Manifests.kt`) into feature packages (`auth`, `agent`, `inventory`, `manifest`, `profile`, `catalog`, `system`, `common`, `config`, `observability`) with one controller and service per feature, applying SOLID principles.
- Controllers take typed `@RequestBody` DTOs and return objects directly instead of `ResponseEntity`; JSON uses the kotlinx-serialization converter (`spring.http.converters.preferred-json-mapper`).
- `/admin/agents` returns a typed `AgentView`.
- Component version, release tag prefix (`v0.2.0-dev.`), Docker `RELEASE_VERSION` defaults and the OpenAPI `info.version` bumped to 0.2.0.

### Fixed
- `scripts/openapi.py` now scans all feature controllers (including class-level `@RequestMapping` prefixes) and reads the relocated `Domain.kt`/`Protocol.kt`.

### Documentation
- Updated `docs/GUIDE.md`, `ARCHITECTURE.md`, `docs/architecture/API.md` and `RELEASES.md` for the new package layout and version.

## [0.1.0] - 2026-10-31 to 2026-11-02

Initial development line (tagged as `v0.1.0-dev.*` prereleases).

### Added
- Initial distributed Minecraft ModSync implementation: protocol, domain, scanner, resolver, Modrinth integration, agent, client, and Spring Boot server with MariaDB/Flyway storage.
- Automatic, gated development prereleases from `main`, with draft/asset verification before publication and checks of effective GHCR push and release permissions.
- Native executable client and agent images (Picocli reflection metadata registered).
- Project guide, README overview, command-by-command usage runbook, client install details.
- Per-phase deploy scripts, support for an external MariaDB in `01-server`, and running deploy scripts from GHCR images without the repository.
- Branch policy, validated CI and pinned Trivy scanning.

### Fixed
- Build alignment: Kotlin 2.3.21 with Java 25, Picocli API exposure, Spring JDBC/security nullability.
- Boot 4 Flyway startup, client-only metadata read as string with retained validation errors.
- Release scripts preserve native version arguments across platforms.
- Reusable Modrinth fixture HTTP connections and isolated fixture/TLS tests.

### Security
- Upgraded Bouncy Castle and removed vulnerable components from release images; updated runtime image security packages.
