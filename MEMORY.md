# Continuity record

## Decisions

- Monorepo is independent of neighboring `olp-server`. User created https://github.com/athegreat90/minecraft-modsync; source was published through the connected GitHub integration. Local origin now points there.
- Separate Host A outbound scanner, Host B Spring/MariaDB control plane, Host C standalone client.
- Local Argon2id accounts; UUID identities; assignment-generation fencing; staged idempotent inventory commits; explicit immutable manifest approval.
- Private/unrecognized artifacts use exact local manual resolution, not binary hosting.
- Java/GraalVM 25 target, Kotlin 2.4.21, Spring Boot 4.1.2, MariaDB 11.4 LTS. Patch/image compatibility still requires builds and scans.
- Standard CLI excludes JLine; TUI is a separate JVM distribution. No optional GUI.

## Implemented source

Ten Gradle modules; domain/protocol; sequential ZIP/TOML/JSON scanner; exact-pin resolver; bounded Modrinth integration; outbound agent with enrollment/retry state and ownership confirmations; JDBC/Flyway schema and role-protected API; profiles/devices; client planning/staging/hash/CRC/journal/rollback; separate Docker stacks; backup/import scripts; TLS distributed fixture; native/release workflow definitions and per-master-commit reconciliation.

## Verification actually executed

- Repository and toolchain inspection; neighboring repository left untouched.
- Python architecture checks: passed.
- Four Python release reconciliation tests: passed.
- Three backup transport tests with a fake Docker/MariaDB executable: passed, including quoted secrets, moved backup paths, corruption rejection and overwrite refusal. These do not constitute a database restore drill.
- Python source compilation: passed.
- Shell syntax checks: passed.
- Java health probe compiled with `javac --release 25`: passed using the available JDK 26 compiler.
- Server and agent Compose configuration validation: passed with non-secret placeholder paths.
- Local Markdown link checks and `git diff --check`: passed at the recorded review stage.
- `./gradlew check`: blocked before Gradle download by DNS resolution failure for services.gradle.org.
- Docker daemon check: denied by sandbox socket permissions.

At the initial local-only checkpoint, no Kotlin test, migration, container, TLS fixture, native executable, release publication or performance benchmark had executed. Subsequent GitHub CI evidence recorded below supersedes that initial build/test limitation. Java 26 is available locally; JDK 25/GraalVM/Gradle are unavailable. The managed runtime status tool and network-policy file are absent. Do not bypass these restrictions.

## Remaining gates and limitations

1. Obtain an authorized runner with JDK 25, Gradle/Maven network access and Docker; compile/fix all modules and execute unit/MariaDB/TLS fixtures.
2. Generate official Gradle wrapper JAR, dependency locks/verification metadata; pin verified image digests/action SHAs; run supply-chain scans.
3. Execute native CLI and agent operations on all supported architectures, including real synchronization rather than help-only smoke tests.
4. Complete Windows state ACL handling, crash/power-loss fault injection, exhaustive authorization tests and security review.
5. Verify generated OpenAPI against live endpoints; implement bounded catalog persistence, upload/backup retention, pagination and configurable freshness thresholds.
6. Embedded providers and opt-in optional mods are implemented but unverified. Automatic compatible dependency expansion remains conservative: missing exact pins block plans.
7. `modsync interactive --tui-home DIR` launches the separate JVM TUI without adding JLine to the standard CLI; verified on Windows in 0.4.7 (banner shown, clean exit), earlier releases failed with `InvalidPathException` and a wrong main class.
8. No Crafty API adapter is implemented; official v2 documentation was located, but filesystem scanning remains the supported integration.
9. Representative CPU/RSS/throughput/sync benchmarks are not measured. Hashes are recomputed each scheduled scan.
10. Configure GitHub branch protections/registry. Development prereleases publish automatically on main after all workflow gates; stable releases and deployment remain separate. No application release is claimed until a visible prerelease and its assets/digests are verified.

## Next steps

Run the documented build on a capable runner, fix concrete failures, execute the restoration drill and platform tests, then update this file and the MVP checklist with evidence. Do not call the MVP production-ready while those gates remain open.

Review follow-up: instance metadata is now explicit and validated against manifests; verified hashes are separate from managed ownership. Backup shell quoting was corrected and exercised by the three passing transport tests. Kotlin behavior remains unverified.

Scanner review: normalized metadata is capped globally at 2 MiB to bound memory; duplicate content/mod IDs now carry explicit evidence. Oversized scans fail without replacing prior inventory.

API contract: generated OpenAPI 3.1 schemas from shared DTOs plus explicit routes; the generator checks controller route drift. Generation/check passed; live endpoint conformance remains unverified.

## GitHub source publication

The user created the public `athegreat90/minecraft-modsync` repository and explicitly requested uploading its contents. Terminal Git remains unable to resolve github.com, so the GitHub integration initialized the repository and imported all 97 tracked files. Remote import commit `430c6274f0dc0e84547bf69ab2dfb3c83786c1c6` has tree `6e5be5a03afa8591511e230b036b69e03f026930`, exactly matching local source commit `63d1ccaa7f56de025c953daa8f03460d7ee18561`. Executable modes were preserved.

Remote branches `main`, `master`, and `feature/distributed-mvp` contain the source. GitHub's default remains `main`; workflows use `master` as the canonical release branch. No release-enable variable, stable release or deployment was activated. CI status is not claimed. A documentation follow-up records this publication.

The API import has a different commit history from the four original local commits, which remain intact. Do not force-push the local history over it. Once terminal network access is restored, fetch and reconcile the histories or use a fresh clone for subsequent Git pushes. No upstream tracking was set against an unavailable local remote object.

## Main branch policy follow-up

User changed the canonical branch requirement to `main` and requested branch protection plus deletion of `master` if identical. GitHub confirmed `main` is already default, and the comparison reported identical commits at `198ba186ff6ef5a8d9b0c3af14f313848f613d60` with zero file differences. Release workflows/reconciliation now target `main`; CI validates main pushes and pull requests.

The current connector cannot update repository administration, protection or delete refs, and terminal `gh` cannot reach api.github.com. Protection and remote master deletion are therefore NOT reported complete. A reviewed administration helper can apply baseline protection and retire the legacy ref after verifying no unique commits or application-code differences. Existing protections are retained rather than overwritten. Publication uses a pull request; do not bypass protections or force-push.

Branch-policy validation: four new repository-policy tests and the four existing release-reconciliation tests passed; Python compilation and OpenAPI drift checks passed. Live administration helper stopped on the initial GitHub read due to network failure, before any settings change or branch deletion.

## CI action resolution correction

Linked job 124672880701 (run 41247166000) and PR job 124674002739 (run 41247543629) both failed during runner setup because `aquasecurity/trivy-action@0.33.1` could not be resolved. CI and release workflows now pin the verified upstream v0.36.0 commit `ed142fd0673e97e23eac54620cfb913e5ce36c25`. Its action.yaml and official release commit were verified through GitHub. Build/test steps never ran in the failed jobs; a new PR run is required to verify later stages.

Follow-up run 41247750936 passed runner/action setup but failed at compileKotlin: Kotlin 2.2.21 only supported JVM 24 while the Java toolchain targeted 25. Kotlin plugins/test dependencies/catalog are upgraded to 2.3.21, a runtime BOM aligns Kotlin libraries, and JVM_25 is explicit. Official Kotlin 2.3 documentation confirms Java 25 bytecode support. CI evidence uploads now include Gradle problem reports and the explicitly selected hidden integration results file; fixture secrets are not selected. Runtime validation is pending the next run.

Run 41248030743 advanced beyond JVM targeting and reported three compile errors: TUI could not access the Picocli type returned by the client API, actor() ignored nullable Spring authentication, and JDBC query maps declared non-null values despite nullable SQL columns. Picocli is now an API dependency of the client library; missing actor authentication returns 401; JDBC maps accurately allow nullable values. Further CI validation is pending.

Run 41248284463 compiled application sources and passed 21 scanner/protocol/resolver/installer tests. Server test compilation found conflicting wildcard imports of JUnit Test and kotlin.test.Test; JUnit imports are now explicit. Review also found first snapshot acknowledgements retained nanoseconds while MariaDB TIMESTAMP(6) only stores microseconds: commit timestamps now truncate before persistence/response, and the existing idempotency integration test additionally checks precision. Database execution is still pending.

Run 41248471822 passed Gradle/package/database/static checks and reached the distributed fixture. Startup dependency review against official Spring Boot 4 documentation found that Flyway core alone no longer supplies auto-configuration and Spring Kotlin requires kotlin-reflect. The server now uses spring-boot-starter-flyway plus kotlin-reflect; a fresh-database application startup test checks actual auto-migration and administrator bootstrap. Fixture subprocess failures/readiness timeouts now retain bounded diagnostics, and Gradle emits full test failure exceptions.

The distributed failure in run 41248471822 occurred at Docker port lookup after backend exit; captured process output was previously discarded. Port-lookup failures now include the bounded backend log tail. That run successfully executed all existing Gradle checks, including MariaDB tests, and all Python/contract/boundary checks before the fixture failure.

Run 41248930631 passed 26 Kotlin/database tests, including the fresh backend auto-migration test, then revealed a fixture networking error: Docker did not publish port 8443 for a backend attached exclusively to internal bridges. The fixture now gives only backend instances an additional ordinary ingress bridge for their localhost-published administration port. Agent/client/data/metadata networks remain separate and internal. Port discovery has a bounded startup retry. No production networking assumptions or TLS checks were relaxed.

Run 41249375173 passed the complete JVM build/package checks, 26 Kotlin/MariaDB tests, 11 Python tests, API/boundary checks and the entire distributed HTTPS fixture: initial/repeated synchronization, server-only filtering, personal profile portability, old-agent fencing, network interruption, backend/DNS migration, MariaDB export/import and rollback. The final security scan failed solely on `.local/integration/pki/key.pem`, a disposable certificate key generated by that fixture. CI and release validation now scan source before fixture key generation; secret/vulnerability scanners, severity and failure exit status are unchanged, and no scan exclusions were added. A fresh full CI run is pending. Native/ARM64 execution, production image scans, releases and performance benchmarks remain unverified.


## Automatic development publication follow-up

Removed the release-enable repository-variable condition from reconciliation and
validation. Latest eligible main is selected first, then reachable historical
commits, including merged commits; active jobs are skipped and failed/canceled
attempts retain a six-hour cooldown from their last update. Native builds now
receive the same generated release version as JVM distributions and images.
Current publication tooling is used even for historical source builds.

Publication checks repository write and actual GHCR push authorization before
creating drafts/tags. Draft retries validate the source/tag, require all platform
and JVM assets, preserve image vulnerability gates and verify downloaded artifact
checksums, manifest and resolvable image digests before and after publication.
Visible releases are verified without mutation; reconciliation reports invalid
releases and failed runs rather than assuming every visible tag is complete.
See docs/deployment/README.md for operation and remaining gates.

Local release tests pass, including ordering/backfill/merge/cooldown/active-run
selection and mocked draft retry, tag mismatch, missing assets, permission denial,
image publication failure and full manifest/registry verification. Live publication
is still pending: terminal gh cannot reach api.github.com; the connected GitHub app
can publish source/PRs but has no new-workflow-dispatch tool. No prerelease has yet
been verified in this follow-up. Do not equate green CI or a draft with publication.


PR #2 (2083cdb7b5905932ae5b68c0a2addd1d5b18a922) CI run 41252836384
passed JVM/database, 20 release tests, repository/backup tests, API/boundary and
source security checks, then failed decoding an empty/non-JSON personal-profile
response in the distributed fixture. Application source matches the previously
passing main tree. A failed-job retry was requested; fixture diagnostics now report
status/response length/correlation and backend log tails on failure, without
printing response bodies or tokens. Root RELEASES.md also documents automatic
publication. Live release validation remains pending.


PR #2 merged as 8c72eab788c45e03c5e56a05ad868e1454dfdb00 after CI
41255153019 passed all JVM/database/Python/source-security/distributed gates.
The full fixture exposed a personal-profile metadata comparison; reading the
JSON string value directly preserved the client-only policy and passed the full
HTTPS/migration/restore/rollback fixture. HTTP regression and bounded fixture
failure diagnostics were added; synchronization DTOs/routes are unchanged.

Reconciliation run 41256231427 dispatched all 18 reachable commits with the new
main head first. A live rerun dispatched nothing, retained active jobs and
reported historical failures in cooldown. Head release run 41256251830 passed
validation, then Windows PowerShell split the unquoted dotted release-version
argument. The follow-up quotes the property and uses Bash consistently for the
native command. Native matrix fail-fast is disabled so all required platforms
report results; publication still requires every platform to succeed. First
visible prerelease and image publication remain pending.


Follow-up PR #3 merged as ae6d401f3d9070b3f511d08999b636e5254c32fa.
Reconciliation dispatched only the two newly reachable commits, latest main first;
earlier attempts remained in cooldown. Head release run 41257085759 passed full
validation and native compilation on Linux x64, Linux ARM64 and Windows x64.
Packaging then failed because the java-library plugin made GraalVM produce shared
libraries (.so/.dll), leaving no CLI executables to smoke-test. Native options now
explicitly select executable images and bind the application main class, retaining
no-fallback compilation and every platform startup/benchmark gate. First visible
prerelease remains pending.


PR #4 merged as c93d74061e3c3eb77476369f46cfa78048d9e125 after its JVM
build/database/configuration checks passed. Its later TLS fixture failure exposed
the actual intermittent profile problem: java.io.IOException, HTTP/1.1 header
parser received no bytes, during a metadata POST after a successful project GET.
The earlier JSON string-value change clarified the invariant but was not the
transport fix. The Python fake Modrinth server used HTTP/1.0 connection closure;
it now serves HTTP/1.1 with its existing explicit Content-Length framing so Java
can safely reuse the connection. TLS validation and all assertions are preserved.
Normal profile checkpoint logs are removed; exceptional metadata failures retain
diagnostics. Native executable builds and first visible publication are pending.


Executable native compilation reached startup on Linux ARM64 in release run
41258213876. The mandatory help smoke test exposed missing reflection metadata
for picocli.CommandLine$AutoHelpMixin, which is instantiated by standard --help
and --version options. Both application reflection configurations now register
this built-in class alongside their existing command classes. Native smoke tests
and benchmarks remain mandatory; no release was finalized from the failed run.

Publication preflight now tests the effective GitHub Actions contents permission by
creating and deleting a uniquely named temporary ref, then verifies push access for
both GHCR repositories. Repository metadata's permissions.push flag was a false
negative for the installation token. The first live probe confirmed the temporary
ref was deleted; GHCR access remains to be checked with the corrected preflight.

On main 8e0c6e0098d6a8df395fd9b24fc940f1a8576152, JVM/database, source-security,
and distributed integration validation passed, but native packaging still failed:
the Gradle Java Library plugin selected Graal shared-library output despite the
per-binary `sharedLibrary=false` setting. The CLI projects now use the Java plugin
and keep their APIs through the normal application/JVM distributions; executable
native outputs remain required and all smoke/benchmark gates remain enabled.

The effective GHCR permission probe obtained push-scoped upload sessions for both
images. GHCR returns HTTP 405 for DELETE on those upload sessions, so the probe now
uses successful scoped session creation as its authorization result and lets empty
sessions expire. No image layer or manifest is uploaded by the probe.

The first main image publication reached the immutable image scan but failed the
unchanged HIGH/CRITICAL gate. Trivy found stale Noble `libssl3t64`/OpenSSL and
`libbrotli1` packages in the pinned Temurin runtime image, plus four Bouncy Castle
findings in `bcprov` 1.82. An initial removal attempt broke Spring Security Argon2
startup because that encoder needs Bouncy Castle indirectly; the dependency remains
and is upgraded to official release 1.86, which includes the flagged fixes. Both
runtime Dockerfiles upgrade those installed OS packages from the current Noble
security repositories. The failed build left an unpublished zero-asset draft; the
patched validation, image scan and visible release are pending.

Both patched images passed the HIGH/CRITICAL Trivy scan and the historical 8b77bb6
publisher uploaded all 15 assets, but GitHub's release-by-tag endpoint returned 404
for its still-private draft. The workflow therefore stopped before checksum, manifest
and digest verification. The publisher now resolves both drafts and visible releases
from the paginated release list, which includes drafts, and tests the draft retry
path before publication. No draft has been made visible yet.

Draft asset verification also avoids `gh release download <tag>`: it downloads each
asset through the authenticated release-asset API by ID, then checks local bytes
against `SHA256SUMS` and the compatibility manifest. This keeps draft retry checks
working even though GitHub's release-by-tag endpoint does not resolve drafts.

## Automatic mod management and quality tooling (branch feat/auto-mod-management)

- Kotlin 2.4.21 / JVM 25 / Spring Boot 4.1.2 / Gradle 9.8.2 verified together; Docker images and workflows now use Gradle 9.8.2 because dependency verification metadata is Gradle-version specific.
- Added: client inventory (V2, V4), publication policy/history (V3), coverage matrix endpoint, auto publication, `modsync auto` (policies, game-running deferral, personal profile support), Thymeleaf dashboard (session + CSRF chain), Detekt 2.0.0-alpha.6 (stable 1.23.8 fails on JDK 25) with legacy baselines, ratcheted Spotless, Dokka, SonarScanner.
- Verified: `./gradlew spotlessApply check dokkaGenerate`; distributed fixture (`scripts/integration/distributed.py`, needs openssl/sh from Git for Windows on PATH and LF shell scripts) incl. the automatic publication -> Host C install -> coverage stage; SonarQube analysis against sonarqube.alexandermora.de with quality gate OK at the last run.
- Not verified: CI workflows themselves (including the Tailscale-based Sonar job, which needs the TS_OAUTH_CLIENT_ID/TS_AUDIENCE/SONAR_TOKEN secrets and a tag:ci ACL grant), native-image builds, Trivy, Sonar branch/PR analysis, performance of auto passes. `scripts/backup` tests fail on this Windows host only because Git's sh cannot find `python`.
- Known limits: Detekt baseline holds 349 legacy findings; private-function KDoc is by convention; auto mode detects a running game only via Java command lines containing the instance path.

## KDoc unification and IDE rebuild fix (0.3.2)

- Decision: `AutoSync.kt` is the KDoc reference style (summary, optional detail paragraph, `@param`/`@return`/`@property`; private functions documented; one-liners only for trivial types). Recorded in `docs/development/CODE_QUALITY.md`. REST controllers document purpose, required role, parameters and returned DTO while keeping the `@XMapping` annotation style that `scripts/openapi.py` parses by regex; configuration and security classes document what they wire.
- Decision: classes touched without a test class receive one (server services use Mockito unit tests; Modrinth/fixtures got `ModrinthTest`/`FixturesTest`). Sonar runs after `check` (`clean check sonar ... -Dsonar.qualitygate.wait=true`).
- Detekt baselines were regenerated with `detektBaseline` only because KDoc and Spotless changed the baseline signatures; entries for now-documented declarations were removed, and no new finding categories were hidden except pre-existing scanner complexity/lambda-name entries that were re-keyed.
- IDE rebuild failure `Dependency verification failed for org.apache.groovy:groovy:4.0.33` (then `groovy-ant`/`groovy-bom` 4.0.33): IDEs resolve every Groovy module from the Gradle distribution `lib/` ("Gradle Libs"), so per-artifact pins fail one module at a time. Decision: trust `org.apache.groovy` at 4.0.33 as a group in `gradle/verification-metadata.xml`; update that version when Gradle is upgraded. Command-line builds never resolve it. Not reproducible locally; the user re-syncs the IDE to confirm.
- Sonar new-code coverage was 75% (2 of 8 lines): only the version-bumped `User-Agent` lines in `Modrinth.call` and `Installer.download` were uncovered. Decision: cover them with tests (local `HttpServer` for Modrinth; `Installer` got an optional `newHttp` client factory so a `FakeHttpClient` can answer CDN downloads offline — a mid-line exception, e.g. a refused connection, does not count as line coverage for Sonar/Jacoco). Per-file new-code coverage can be read with `GET /api/measures/component?component=<key>:<path>&metricKeys=new_uncovered_lines,new_lines_to_cover` (the token cannot call `component_tree`).
- Decision: version bumped 0.3.1 -> 0.3.2 (patch: comments, docs, tests, build-integrity; no API or behavior change). Locations: `build.gradle.kts`, Dockerfiles, release scripts/tests, `scripts/openapi.py` + regenerated `openapi.json`, docs, User-Agent strings. `ApiFlowIntegrationTest` keeps its fixed component version `0.3.1` because the server only requires >= 0.2.0.
- Process note: do not run overlapping Gradle builds in the same checkout; a concurrent run deleted test result files and failed `:modsync-server:test`.

## Administrator user management (branch feature/ui-user-management)

- Decision: scope is CLIENT-only. The dashboard lists ADMIN rows read-only and the service rejects any change to a non-CLIENT row, so privilege escalation and "last active administrator" are unreachable by construction. No CLIENT web area (`/ui/me`), no self-registration, no ADMIN creation in the UI.
- Decision: accounts are disabled, never deleted (devices, profiles and history keep their references). `users.enabled` (V5, additive, default TRUE) is enforced in `AuthService.login`/`refresh`, the API `Guard` (join on `users`) and the dashboard authentication provider. Disabled accounts fail with the same 401 / `/login?error` as a wrong password and only after the password check; the dashboard uses a post-authentication check because Spring's default pre-check would answer faster for disabled accounts.
- Decision: dashboard sessions are tracked with Spring's `SessionRegistry` (unlimited concurrency) so `UserSessionRevoker` can expire them; expiry runs after the transaction commits. Expired sessions redirect to `/login?expired`. The registry is in memory, consistent with the single-instance deployment and the in-memory throttles.
- Decision: "disable" deletes credentials but keeps devices registered (enable restores access); "revoke devices" is permanent because `AuthService.login` answers 409 for a revoked device id, so it needs an explicit confirmation that the controller also enforces. Password reset is admin-typed with confirmation; generated temporary passwords and forced first-login change were deferred (they need a must-change column and a client change-password endpoint).
- Decision: session cookie defaults changed to `HttpOnly`, `SameSite=Strict`, `Secure=true` (override `MODSYNC_SESSION_COOKIE_SECURE=false` for plain HTTP) with an explicit 30 minute timeout. Tests set it to false because `java.net.CookieManager` drops Secure cookies over HTTP.
- Decision: tests follow the repository pattern (real server, `HttpClient`, MariaDB Testcontainers) instead of adding MockMvc or spring-security-test; shared helpers are `TestBrowser` and `ApiProbe` in `TestSupport.kt`.
- Verified: new tests pass against MariaDB: `UserManagementServiceTest` (10), `UserManagementIntegrationTest` (12), `AccountStatusIntegrationTest` (2), `UserStatusMigrationTest` (1); the complete `:modsync-server:test` suite passed (10 min 30 s), as did `detekt` and `spotlessCheck` for the server, `scripts/check-architecture.py` and `scripts/openapi.py --check`. A mutation check (making `RegistryUserSessionRevoker` a no-op) made `disableAndEnableLifecycle` fail, so the live-session expiry assertion is meaningful.
- Process notes: `UserManagementIntegrationTest` first failed in the full run because the dashboard limits sign-ins to 10 per minute per address and each test signed in separately (HTTP 429, empty `Location`); it now shares one administrator session. `:modsync-agent:test` failed once with `Cannot add default access-filter.json` (GraalVM agent options) in a first full run, passed on an identical rerun on this branch and on `origin/main`, and the agent module is untouched; treated as transient. Run Gradle through `python scripts/gradle.py` on this Windows machine (`./gradlew` calls `python3`, which is the Microsoft Store stub).
- Not verified: SonarQube (the CI `sonar` job runs only on `main`, needs Tailscale and `SONAR_TOKEN`), CI workflows, a manual browser pass with a screen reader or Lighthouse accessibility audit, timing parity of disabled versus wrong-password dashboard logins (designed for, asserted only through identical redirects), and behavior of real clients when their account is disabled.
- Known limits: dashboard login throttling is per address, not per username; failed logins are not audited; `login.html` still has an inline `style=` that the CSP blocks (pre-existing); no per-device revocation list in the UI.

## Release 0.4.0, merge and post-merge findings

- Decision: feature PR #21 was marked ready and squash-merged as `cd6c32d` because the repository history uses one squash commit per PR with a `(#N)` suffix; no AI attribution lines were added to commits or the PR body (user's global rule overrides the harness default). The feature branch was kept, not deleted.
- Decision: version bump 0.3.2 -> 0.4.0 (minor). Reasons: a new user-facing capability, an additive Flyway migration (V5) and a behavior change in session cookie defaults justify more than a patch; nothing is removed or incompatible, so not a major. Wire protocol 1 and `COMPONENT_VERSION` (minimum component compatibility 0.2.0) are unchanged because no API or DTO changed. Version locations changed: `build.gradle.kts`, both Dockerfiles, `scripts/openapi.py` plus regenerated `docs/architecture/openapi.json` (generated with `python scripts/openapi.py`, then `--check`), `scripts/release/reconcile.py` and `test_reconcile.py`, `Modrinth` and `Installer` `User-Agent` strings with their tests, `RELEASES.md`, `docs/deployment/README.md`, `docs/GUIDE.md`.
- Finding: post-merge CI on `main` failed. The `validate` workflow's Sonar job and the dev-release `validate` job for `cd6c32d` both failed on `UserManagementIntegrationTest.listSearchesFiltersAndPages` (line 185, `assertTrue(disabled.contains("badge bad"))`). Root cause: the test disabled users with `LIKE 'prefix%0'` over random hex suffixes, so with 27 users there is a (15/16)^27, about 17.5%, chance that none matches and the disabled filter returns nothing. It passed locally by luck. The PR's own `validate` run (which does not run Sonar) passed before the merge.
- Decision: fixed on branch `fix/user-list-test-flake` through a PR, never directly on `main`: the test now runs `UPDATE ... ORDER BY username LIMIT 3` and asserts the update count (3) and exactly three `badge bad` badges. It was run three times in a row locally before pushing. Lesson: integration tests must not derive their fixtures from random data that decides which rows match; assert counts that the test itself sets up.
- Finding (not caused by this work): the two dev-release runs on `3282a3c` failed in the `publish` job with `Release version does not identify source commit` (`scripts/release`), after `validate` and the three native builds succeeded. It predates this change and was not investigated or fixed here; it needs its own look before the next dev release can publish.
- Finding: the `sonar` job is skipped on pull requests and only runs on `main`, so SonarQube results for this feature become available only after a merge; this is why the flake surfaced late. Sonar's own quality-gate result for `cd6c32d` was not obtained because the job failed at the test step before analysis.
- Process notes: after the merge, `reconcile-main-releases` succeeded and dispatched the release run for `cd6c32d`, which failed at `validate` because of the flake. A scratch worktree of `origin/main` used to reproduce the agent-test failure could not be removed by git (`Filename too long`); it was deleted with `cmd /c rmdir /s /q` and pruned.

## Duplicate mod versions on the client (branch fix/client-mod-version-deduplication, release 0.4.1)

- Finding (root cause): `Resolver.plan` matched installed files to artifacts by file name only. An older jar with another file name was `SKIP` ("Preserve unmanaged") next to the freshly installed version, `AutoSyncRunner` returned `UpToDate` for plans without mutating operations, and an unchanged revision skipped scanning for 24 hours. Managed older jars were `REMOVE_MANAGED`, which the install/update policies reject.
- Decision: identity is the mod id from verified JAR metadata. `ModInfo(id, version, minecraftRange, loaderRange)` is read by the scanner (`ModMetadataParser`: neoforge.mods.toml, mods.toml, fabric.mod.json; `${file.jarVersion}` resolved from `MANIFEST.MF`) into `ModEntry.mods`, and the server copies the scanned mods of the hash-identical inventory file onto `Artifact.mods` (`withInventoryMods`). Both fields are additive. Modrinth `versionId` is never used for ordering.
- Decision: `ModVersion`/`VersionRange` (domain) order versions and return `INCOMPARABLE` instead of guessing; unknown qualifier words, placeholders, blank and 19+ digit segments are unparseable. Known limit: versions with a Minecraft prefix (`1.21.1-3.2.0`) compare correctly only against the same shape.
- Decision (policy): a pinned artifact always wins; older or equal duplicates are `REMOVE_MANAGED` when ModSync owns the file, `MANUAL_ACTION_REQUIRED` otherwise, and `QUARANTINE_DUPLICATE` after `sync plan --approve-removal FILE` (approval recorded in `SyncPlan.approvedRemovals`, so `Installer.apply` re-derivation matches). A newer installed version than the server pin, unestablished order, multi-mod jars and two selected artifacts with one mod id are `CONFLICT`. Without a pin the highest version that verifiably supports Minecraft (and the loader when the instance pins one) is kept; no verifiable compatibility means conflict. Automatic mode never removes unowned files.
- Decision: `Installer.apply` scans the downloaded jars and refuses, before any change, a result with two files for one mod id, so legacy manifests without `Artifact.mods` cannot install a second version. Removed files stay recoverable in the session backup and `sync rollback` restores them.
- Decision: `AutoSettings.modsFingerprint` (names, sizes, mtimes, no hashing) gates the unchanged-revision fast path; settings without it force one full pass. Duplicates among installed files (`duplicateMods`) block `UpToDate` even when the manifest cannot link them; the outcome is `Pending` and the inventory activity `SYNC_PENDING`.
- Decision: the CLI hides exception messages by design, so `sync verify` prints `DUPLICATE ...` lines to stdout before failing.
- Process: the repository `gradlew` needs `python3`; on this Windows machine use `python scripts/gradle.py <tasks> --offline`. Do not run two Gradle builds at once in one checkout.
- Verified: full `check` (JDK 25, Docker available so the MariaDB integration tests ran): 284 tests, 0 failures, 1 skipped (pre-existing), Detekt and Spotless clean on every module; `scripts/openapi.py --check`, `scripts/check-architecture.py` and the 10 release reconciliation tests pass. New tests: `ModVersionTest` (13), `ScannerModInfoTest` (6), `ModInventoryTest` (3), `ArtifactModsTest` (2), `DuplicateResolutionTest` (20), `InstallerDuplicateTest` (6), `AutoSyncDuplicateTest` (6), `ClientCommandsTest.verifyRejectsDuplicateMods`.
- Not verified / limits: manifests published before 0.4.1 carry no `Artifact.mods`, so the planner cannot link their artifacts to older installed files until a new revision is published (the installer safety net and `duplicateMods` still block); personal-profile artifacts carry no mod identity either; a failure in the middle of `apply` was not injected (the existing journal rollback tests cover it, plus a rollback after an approved replacement); the Gradle wrapper still depends on `python3`.
- Outcome (supersedes the earlier "Not verified: SonarQube" and "Sonar quality-gate result not obtained" notes): after PR #22 merged as `7b79a59`, `validate` passed including the Sonar job with `sonar.qualitygate.wait=true`, `reconcile-main-releases` passed, and the dispatched release run passed `validate`, the three native builds and `publish`, creating the prerelease `v0.4.0-dev.20261113150247.7b79a591f0307b82f15a242158a46525c84ee4fb`. The `Release version does not identify source commit` publish failure seen on `3282a3c` did not recur; its cause was never investigated, so it is unexplained rather than fixed.
- Still not verified: a manual browser or accessibility pass of the new pages, timing parity of disabled versus wrong-password dashboard logins, and the behavior of real clients when their account is disabled.

## TUI launcher fix and Sonar-gated releases (PR #31, branch fix/interactive-launcher, release 0.4.7)

- Changes: `modsync interactive` now builds the child JVM command in `interactiveCommand()` (class path `lib<sep>*` as a plain string, because `*` is illegal in a Windows `Path`; main class `de.alexandermora.modsync.client.tui.InteractiveKt`; `--enable-native-access=ALL-UNNAMED`). `modsync-client-tui` gained its first tests (9, via the extracted `runSession`). `reconcile.yaml` now starts from `workflow_run` of `validate` (success only) instead of the push; hourly/manual runs require a successful `validate` run for the tip of `main`. `gradle.properties` enables `org.gradle.tooling.parallel=true`.
- Verified: PR checks `validate` and `integration` passed (`sonar` is skipped on PRs by design). After the squash merge (`5f74e49`) `validate` passed including `sonar`; `reconcile-main-releases` did not run on the push itself and started only afterwards via `workflow_run`; it dispatched `development-release` for `5f74e49`, which passed `version`, `validate`, `integration`, the three `native` jobs and `publish`. Published prerelease: `v0.4.7-dev.20261114143733.5f74e499400cd7dd80d1a0b3b110a4b46fe53c4c`. Asset contents and image digests were not inspected separately.
- Manual check on Windows: the built client's `interactive --tui-home` showed the banner and exited 0. `doctor` inside the TUI was only run against an empty state directory (`NoSuchFileException`), so it has not been seen succeeding against a real configuration.
- IDE build failure (`Unable to delete directory ... plugin-spec-builders`): reproduced from the CLI in the OneDrive checkout; fixed by `gradlew --stop` and deleting `build-logic/build`. Root cause is file locking by OneDrive or a stale daemon. Durable fix is keeping the clone outside OneDrive (documented in `README.md`).
- Limit: the Sonar gate covers the tip of `main` only. Historical commits released by backfill are not individually gated.

## Angular UI, Google/GitHub sign-in and the Norse design (0.5.0, branch feat/angular-valhalla-ui-sso)

Decisions and why:
- **One artifact.** `frontend/` is built by npm inside Gradle (`installFrontend`/`buildFrontend`, `-PwithoutFrontend` skips them) and copied into `static/ui` of `modsync-server.jar`. Docker builds the frontend in a Node stage and passes `-x installFrontend -x buildFrontend`; the runtime image is still JRE only. Release workflow runs `setup-node` without a lockfile cache because historical commits have no `frontend/`.
- **Routes.** `/ui/**` SPA (explicit allow-list in `SpaController`, so it can never capture `/ui/api`), `/ui/api/**` JSON on the existing dashboard chain, `/api/v1/**` untouched. Thymeleaf removed after the parity suites were rewritten to the JSON API.
- **CSRF/cookies.** `CookieCsrfTokenRepository.withHttpOnlyFalse()` with the plain request handler (token never rendered in HTML) plus `CsrfCookieFilter`; side effect: no anonymous session before login (the rotation test now checks the token rotates). `SameSite=Lax` because Strict drops the cookie holding the OAuth state on the cross-site return. CSP: `script-src 'self'`, `style-src 'self' 'unsafe-inline'` (Angular runtime styles; nonce-based CSP would need dynamic `index.html`).
- **401 vs redirect.** `DelegatingAuthenticationEntryPoint`: `/ui/api/**` gets 401, browsers go to `/ui/login`. The first attempt (`defaultAuthenticationEntryPointFor`) silently turned every browser redirect into a 401; the integration suite caught it.
- **SSO model.** `external_identities(provider, subject)` -> user; sign-in only for linked identities; link intent (5 minutes, bound to the signed-in user and provider) stored in the session by a CSRF-protected POST; `SsoUserServices` returns a principal named after the local user id with the stored role, so `SessionRegistry` revocation works (`RegistryUserSessionRevoker` now also matches `AuthenticatedPrincipal`). GitHub scope `read:user` only (email unused); PKCE for both providers (GitHub documents S256 support). Registrations exist only when client ids are set (`@ConditionalOnExpression`), so deployments without credentials are unchanged.
- **Kotlin placeholders** use the multi-dollar form (`$$"${...}"`) as in the existing code; no escaped `\${`.
- **Frontend tests.** Vitest via the Angular builder, 43 tests, 94% line coverage; axe-core checks on four pages. A component-level `ASSIGN_LOCATION` token makes the provider redirect testable.
- **Sonar/CI.** Root Gradle module analyses `frontend/src/app`; the `sonar` job runs `npm run test:coverage` and rewrites LCOV paths; separate `frontend` job; `org.gradle.caching=true`. Docs link check runs in `validate`.

Verification actually executed (Windows, JDK 25, Docker Desktop running):
- `./gradlew check dokkaGenerate :modsync-server:bootJar` green after the cutover (including every Testcontainers suite, 3m18s); jar contains `static/ui/index.html`.
- `npm run lint`, `npm test` (43), `npm run test:coverage` (94.2% lines), `npm run build` (initial ~74 kB gzipped).
- `docker build -f docker/server/Dockerfile .` succeeded; compose smoke with `compose.sso.yaml` and empty provider ids: `/api/v1/info` 200, `/ui/index.html` 200, `/ui` 302 to `/ui/login`, `/ui/api/sso/providers` `{"providers":[]}`, `/ui/api/overview` 401. (Docker Desktop on Windows rejects the `tmpfs: /tmp:...mode=1777` entry of `compose.yaml`; a temporary override was used. Pre-existing.)
- `scripts/openapi.py --check`, `check-architecture.py`, release/repository/docs unit tests pass; `scripts/backup` tests fail on Windows only (shell paths), unrelated.

Not verified / outstanding:
- Real Google and GitHub sign-in (needs the maintainer's credentials); the provider consoles were checked only against official documentation.
- (Resolved in 0.5.1, see the follow-up section below.) Sonar analysis of the frontend and the quality gate: the scanner cannot bootstrap outside the tailnet; the first CI run on `main` decides. CI wall-clock was **not** measured after the change (baseline before: validate 423-460 s, integration 310-545 s, sonar 712-976 s, critical path = sonar, 12-16 min); the added `frontend` job runs in parallel and Gradle now also runs `npm ci` and `ng build`, so compare the first runs against that baseline before claiming no regression.
- Browser-level viewport tests (320-1440 px), contrast measurement and screen-reader checks are not automated; mobile and WCAG 2.2 AA are therefore only partly evidenced (stacked tables, touch targets and axe rules are implemented and unit-tested).
- `docker/server/.env.example` was not updated (the tool session could not read that directory); variables are documented in `compose.sso.yaml` and `docs/security/SSO_SETUP.md`.
- Known limits: no administrator screen for other administrators' provider links; per-address throttling only; sessions in memory.

## Quality gate, releases and CI timing after 0.5.0 (0.5.1)

- **Gate failure and fix.** The first `main` run of 0.5.0 (`44f27dc`) failed the SonarQube gate on one condition: `new_violations` 6 > 0 (coverage on new code 85.3% >= 80%, duplication 1.06% <= 3% both passed, no hotspots). All six were `typescript:S2699` in frontend tests that only called `http.expectOne(...)`. Fixed in PR #34 by asserting the request method or body; no rule was suppressed. The same PR removed the single duplicated block Sonar found (17 lines of command/notice/error handling shared by the server, user and account pages) with `core/api/run-command.ts`. The second `main` run (`009d053`) passed the gate.
- **How the gate was read.** The Sonar API needs a token, so the conditions and issues were read through the maintainer's logged-in Chrome session (`/api/qualitygates/project_status`, `/api/issues/search?inNewCodePeriod=true`, `/api/measures/component_tree`). The extension disconnected repeatedly; the fallback is `! curl -u <TOKEN>:` run by the maintainer.
- **Release gate behaved as designed.** While `44f27dc` failed `validate`, its `workflow_run` reconcile was skipped and the scheduled reconcile failed; after `009d053` passed, one reconcile dispatched both unreleased commits and two release runs passed all seven jobs. Prereleases: `v0.5.0-dev.20261114184241.44f27dcde08ea1818a755c595b66de7dc415a468` (PR #33, original 0.5.0 code) and `v0.5.0-dev.20261114192712.009d05340f91f6c98c68a613ecdb11a9e750b778` (PR #34, the latest; `44f27dc` is its ancestor). Assets and image digests were not inspected.
- **CI timing (measured, `main`).** `validate` 348-406 s (baseline 423-460 s, helped by the Gradle build cache), `integration` 440-452 s (baseline 310-545 s), `frontend` 27-31 s (new, parallel), `sonar` 1015-1078 s (baseline 712-976 s); after PR #35 (`test jacocoTestReport sonar --info` instead of `check`) the next `main` run took 696 s with `validate` 339 s and `integration` 471 s, back inside the baseline (one run, so not yet a trend). `sonar` is the critical path and is about 100 s over the baseline, so the 10% target is **not met**. Breakdown of the 1078 s run: Gradle build and server tests about 3 minutes (`npm ci` and Angular coverage 9 s), the `:sonar` task 13.6 minutes (scanner analysis plus the quality-gate wait, `sonar.qualitygate.timeout` 300). Removing duplicated builds therefore cannot close the gap; the analysis does.
- **Done in 0.5.1.** The `sonar` job runs `test jacocoTestReport sonar --info` (no repeated lint/Dokka/boundary checks) so the next `main` run logs per-sensor timings; deprecated API uses were replaced. Gradle build cache stays enabled. Sonar runs only on `main` and its tailnet identity trusts only `refs/heads/main`, so every Sonar experiment needs a merge.
- **Next step.** Read the `--info` sensor timings, then target the dominant sensor (candidates: the JavaScript/TypeScript sensor over `frontend/src/app` with three tsconfig files, the Kotlin sensor over ten modules, or the server-side compute-engine wait). Do not claim the target met before a run shows it.
- **Release retention (0.5.1).** The repository had 30 development prereleases for 15 versions (for example 10 for 0.1.0). Deleting old releases is not enough because `reconcile.py` derives "released" from the existing releases and would rebuild every deleted commit (about 25 minutes each). Decision: only the newest build of each version is kept; the reconciler marks a commit superseded when a later commit of the same version has a verified release (version read from the commit's own `reconcile.py`, unknown versions never skipped), and `prune.py` deletes the older published releases and tags (dry run by default). Executed after the reconciler change was merged (PR #35) and its `main` run was green: the dry run listed 9 deletions and `prune.py --apply` removed them with the maintainer's own `gh` credentials (30 -> 21 releases): four 0.1.0, one each of 0.2.1, 0.3.1, 0.4.0, 0.4.7 and one 0.5.0 (`44f27dc`). The 7 remaining drafts (five 0.1.0, one 0.2.1, one 0.3.0, all with 0 assets, leftovers of failed publish attempts) were then deleted by hand with `gh release delete <tag> --cleanup-tag --yes` at the maintainer's request, leaving 15 releases, one per version. The 0.3.0 version has no published release (its only release was a draft on the release-floor commit, which the reconciler skips as unpublishable). GHCR image tags for the deleted versions are not touched (needs a `delete:packages` token). Order matters: merge the reconciler change first, then prune.
- **Windows client upgrade (2026-11).** The client install is `%LOCALAPPDATA%\ModSyncDeploy` (`bin\modsync.exe` plus versioned copies, and `tui\bin` + `tui\lib`). Upgrading from a release: download `modsync-windows-x64.exe`, the TUI zip and `SHA256SUMS`, verify the hashes, rename a running `modsync.exe` before copying the new one (Windows allows renaming a running exe), and swap the TUI folder only after the TUI's `java.exe` (classpath `tui\lib\*`) has ended. An in-place `rm` of locked jars deleted the launcher scripts once before failing; always take a backup copy first and never delete before the replacement is in place. `modsync --version` prints nothing in the native build, so verify by checksum.
- **Still outstanding:** browser-level viewport tests, real Google/GitHub sign-in with credentials, `docker/server/.env.example` (not readable by the tooling session), no administrator screen for other administrators' provider links.

## Login redirect and Classify focus (0.5.2)

- **Reported:** "Classify does nothing" and "after login nothing happens until I type https://modsync.alexandermora.de/ui". Both were reproduced in the maintainer's signed-in Chrome session and with curl.
- **Classify:** the form for the selected mod renders at the top of the "Server mods" section while the clicked button can be thousands of pixels lower (94 mods): measured form top 927 px, button 7007 px. Fix: `afterNextRender` scrolls the form into view and focuses the reason field; unit test added (`scrollIntoView` is stubbed in the jsdom specs).
- **Login:** the production deployment sits behind a TLS proxy and runs with the default `MODSYNC_FORWARD_HEADERS=none`. A wrong login answers `Location: http://modsync.alexandermora.de/ui/login?error` and an anonymous `/ui` answers `http://.../ui/login`; Tomcat and Spring build the absolute URL from the plain-HTTP connection. The session cookie is `Secure`, so the browser is sent to an origin that does not carry it. Typing the https URL works because the cookie is sent there. Fix is configuration, not code: `MODSYNC_FORWARD_HEADERS=framework` on Host B (the compose file already passes it through). Two integration tests prove `framework` yields `https://<forwarded host>/ui/login` and that the headers are ignored by default (so reaching port 8080 directly cannot steer redirects). Making redirects relative in code was rejected: Tomcat absolutizes `sendRedirect` anyway, and the correct behaviour behind a proxy needs the forwarded headers regardless.
- **Why it was missed:** the new SSO guide called the setting necessary for SSO callbacks, but password sign-in needs it too; the docs now say so and list the symptom.
- **Server state found while diagnosing (Survival):** publication policy had been `MANUAL`; the maintainer asked for `TRUSTED_AUTO` and `oreharvester` as `BOTH_REQUIRED` (both applied through the dashboard API). `TRUSTED_AUTO` cannot publish this server because six files (`autopickupmod`, `craftlocator`, two `*-local.jar`, one `*-dev.jar`, `sethome`) are not identified by Modrinth and auto-publication always requires review for those; revision 5 therefore still needs the manual preview/publish route with an administrator token (`scripts/admin.py`, `docs/USAGE.md` section 3.4). The client auto-sync fails until then because the manifest pins 15 older mod versions that clash with newer unmanaged copies (`Installer.requireNoDuplicateMods`).

## Historical releases cannot be published by the workflow token (branch fix/reconcile-unreleasable-commits, release 0.4.6)

- Result of re-dispatching `7c29453` and `cd6c32d` after #27: `version`, `validate`, `integration` and the three `native` jobs all passed (so the per-source Gradle fix and the version-prefix fix from #25 work), then `publish` failed in `preflight()`: `POST git/refs` -> `403 Resource not accessible by integration`. Nothing was published and no tag or draft was created.
- Experiment (throwaway PR #28, closed and deleted; a `pull_request` workflow with `contents: write` that tried `POST git/refs` for a branch and a tag at the `main` tip and at both historical SHAs): tip -> 201 for branch and tag; `7c29453` and `cd6c32d` -> 403 for branch and tag. All probe refs were deleted (0 left).
- Cause (strongest explanation, not isolated): the commits' `.github/workflows` differ from `main`'s, and the default `GITHUB_TOKEN` cannot create refs at such commits (it lacks the `workflows` permission). I did not separate "differs in workflows" from "is not the tip" because no non-tip commit with identical workflows exists. All releases published so far were the tip at the time, consistent with this.
- Decision: the reconciler skips commits whose `.github/workflows` git tree differs from the tip's (`unpublishable()`), reports them and excludes them from `remaining`. Rejected: a PAT or GitHub App token with `workflows` scope (new long-lived credential for low value), running the probe at the main tip only (the tag creation at the old commit would fail next), and moving `RELEASE_FLOOR` (would have to move after every workflow change).
- Consequence to remember: after any PR that changes the workflows, older unreleased commits become permanently unpublishable. The tip is always releasable, and the reconciler runs on every push, so this only affects backfill of intermediate commits. `7c29453` still has an empty draft release from 2026-11-06.

## Dependency updates (branch chore/update-dependencies, release 0.4.5)

- Inventory: dependencies are declared inline in each module's `build.gradle.kts` and in `build-logic` (`gradle/libs.versions.toml` is referenced by nothing and had drifted, Kotlin 2.3.21 versus the real 2.4.21; it now mirrors the versions in use). Already latest stable: Kotlin 2.4.21, Spring Boot 4.1.2, Spotless 8.11.0, Dokka 2.3.0, JUnit 6.1.3, picocli 4.7.7, Detekt 2.0.0-alpha.6 (only alpha published).
- Updated: kotlinx-serialization-json 1.13.0, JLine 4.7.0, tomlj 2.2.0, MariaDB JDBC 4.0.0 (kept off the 3.x line: the integration tests and the distributed fixture exercise it), Testcontainers 1.21.4, kotlin-logging 8.0.7, slf4j-simple 2.0.20, SonarScanner for Gradle 7.6.0.18749, temurin 25.0.5_8, MariaDB image 11.4.13, GitHub Action majors (checkout v7, setup-java v6, setup-gradle v6, upload v7, download v8, docker login/buildx/qemu v4).
- Deliberately not updated: GraalVM Native Build Tools 1.x (a major that only the release `native` jobs on three platforms can validate; do it as its own PR) and Testcontainers 2.x (renamed artifacts, API changes).
- Mechanics: the (gitignored) `gradle.lockfile`s enforce the old versions locally, so the first build failed with "strictly 1.9.0 ... Dependency Locking"; they were regenerated with `--write-locks` (CI has no lockfiles). Checksums: `--write-verification-metadata sha256` added 32 entries, every one cross-checked against the companion `.sha512/.sha256/.sha1/.md5` published on Maven Central or the plugin portal (0 unverified). Old entries are not pruned because older sources still need them. One Spotless violation appeared because `mariadb:11.4.13` made a one-line `companion object` one character longer; fixed with `spotlessApply`.
- Verified locally: full `check dokkaGenerate bootJar installDist` with Docker (Testcontainers MariaDB 11.4.13 with the 4.0.0 driver) - BUILD SUCCESSFUL in 6m11s. Verified by CI on the PR: `validate` and `integration` (distributed fixture, including the new Docker images). Verified only after merge: the release job with the new action majors (`download-artifact`, `docker/*` are exercised only there).

## Per-source Gradle in releases (branch fix/release-gradle-per-source, release 0.4.4)

- Finding (regression of my own Gradle 9.9.1 change, found by dispatching `release.yaml` for `7c29453` and `cd6c32d` as the end-to-end check of #25): both runs failed in `validate` and the three `native` jobs with dependency verification errors, `publish` skipped, nothing published. `release.yaml` comes from `main` (hard-coded `gradle-version: 9.9.1`) but builds the old source, and that source's `gradle/verification-metadata.xml` was generated for 9.8.2 (kotlin-dsl 6.7.6, Kotlin 2.4.10 build-logic artifacts). `main` itself was never affected (the 0.4.3 release passed in 14 min).
- Decision: build each source with the Gradle it pins. The `version` job extracts it from the source's `gradle-wrapper.properties` (tested on `7c29453` and `cd6c32d` -> 9.8.2, current -> 9.9.1), validates it against `^[0-9]+\.[0-9]+(\.[0-9]+)?$` and exposes it as a job output used by `validate` and `native`. Rejected: adding both Gradle versions' checksums to old commits (would rewrite immutable history) and building historical sources with the current Gradle (breaks whenever the toolchain moves).
- Lesson: any toolchain change in `release.yaml` must be checked against a historical SHA, not only against the head; the PR checks cannot see it because `release.yaml` only runs for reachable `main` SHAs after merge.
- Verified locally: extraction on three sources, actionlint, release unit tests. Verified after merge: see the release run results recorded below once re-dispatched.

## Pipeline speed and Gradle 9.9.1 (branch ci/faster-pipeline, release 0.4.3)

- Measured (runs 43538790454, 43538582086, 43579810024): release 72 min wall = `validate` 13 + `native` 5 (parallel) + `publish` 53; validation workflow 27 min = `validate` 14.6 then `sonar` 12.3 sequentially. Inside `publish` the arm64 Gradle build under QEMU took 1637 s (server) and about 1406 s (agent) versus 159 s for amd64; server and agent images are built one after the other.
- Decision: pin the Dockerfile build stage to `--platform=$BUILDPLATFORM` (artifact is JVM bytecode/scripts, so identical on both targets). Rejected: prebuilt-JAR Dockerfiles, buildx GHA cache, self-hosted ARM runners (more moving parts for a few minutes), and concurrent image builds in `publish.py` (security-sensitive script, small gain after the fix; revisit only if publish is still slow).
- Decision: split `release.yaml` into `version` -> (`validate`, `integration`, `native`) -> `publish` and `ci.yaml` into `validate` + `integration` (+ `sonar` without `needs`). The fixture now runs in its own workspace, so it can never scan its own disposable TLS keys; `publish` still needs every gate and the full re-validation of the exact SHA is kept.
- Gradle 9.8.2 -> 9.9.1 (latest stable, built 2026-11-10; 8.14.7 is only a backport of the old line). The first full `check` failed at configuration time with dependency verification errors, as expected: the kotlin-dsl plugin version is tied to the Gradle version (6.7.6 -> 6.7.13) and pulls Kotlin 2.4.21 `kotlin-assignment` / `kotlin-sam-with-receiver` build-logic artifacts. I regenerated the metadata with `--write-verification-metadata sha256` and kept only entries I verified (9 artifacts: Maven Central `.sha1`/`.md5` companions matched; the three plugin-portal artifacts via the portal's content-addressed URLs, the `.pom` only by one source). These are trust-on-first-use like every other "Generated by Gradle" entry.
- Verified locally before committing: full `check dokkaGenerate bootJar installDist` on 9.9.1 (BUILD SUCCESSFUL, tests included), `check-architecture`, `openapi --check`, release unit tests, actionlint on both workflows (one pre-existing SC2193 warning in `release.yaml`, unchanged), and multi-arch `docker buildx build` of both Dockerfiles: a single Gradle step on linux/amd64, agent for both platforms in 171 s, and the arm64 agent image runs (`aarch64`, Java 25).
- Not completed locally: `scripts/integration/distributed.py` (the background run was stopped by the host running low on memory) and the `scripts/repository` unit tests (they were queued after it); both are covered by the new `integration`/`validate` jobs on the PR.
- Not verifiable locally: the real GitHub job timings (the release workflow only runs for reachable `main` SHAs and publishes) and `scripts/backup` tests, which need a working `python3` on Windows (2 failures identical on `main`; they pass on the Linux runners).

## Historical release publication failure (branch fix/release-historical-version-check, release 0.4.2)

- Finding (root cause): runs 43567237196 (`cd6c32d`) and 43535610893 (`7c29453`) passed `validate` and all three `native` jobs and failed only in `publish` with `ValueError: Release version does not identify source commit`. `validate` checks out the historical commit and computes the version with that commit's own `reconcile.version()` (hardcoded prefix: `v0.3.2-dev`, `v0.3.0-dev`), while `publish` intentionally runs main's tooling (`release-tools` copy) and compared the entire string with main's `v0.4.1-dev...`. Each version bump therefore broke publication of every unreleased older commit, and the hourly reconciler (6h cooldown) kept re-dispatching them. Head commits worked because tooling and source agree.
- Decision: keep running main's publication tooling for historical sources (unchanged), and relax only the prefix. `publish.identifies_source(version, expected)` requires the tag to match `TAG_PATTERN` and the `<UTC stamp>.<full sha>` suffix to equal the one derived from the checked-out commit. The semver prefix is the source's own version and is correct for a historical build; the suffix is what binds a version to its commit, so the security intent of the check is kept. Rejected alternative: compute the version in `validate` with main's tooling, which would label 0.3.x sources as `v0.4.x-dev`.
- Verified: RED observed first (`test_historical_source_keeps_its_own_version_prefix`), then 24 release tests pass, including rejection of a different SHA, a different timestamp, a short SHA, a missing `-dev` suffix and a prefixed or suffixed tag. `scripts/openapi.py --check` passes after the bump.
- Not verified: an end-to-end publish of a historical commit; that needs a dispatch of `release.yaml` on `main` after merge (the fix only takes effect on main because `publish` copies main's tooling).
- Audit of all 130 failed runs among the last 200 (GitHub keeps no older ones): (1) ~50 early-November runs (picocli classpath/AutoHelpMixin in native-image, `distributed.py`, `ModuleNotFoundError: reconcile`, `mkdir -p artifacts`) are historical commits below `RELEASE_FLOOR`, fixed at head, and no longer dispatched; (2) `publish` version mismatch: 45 runs on 8 commits since Nov 4, fixed above; (2b) 3 `publish` runs (Nov 5-6, `aa21374`, `7c29453`) failed the Trivy HIGH/CRITICAL scan of the pushed image (CVE-2026-109518, fixed by the apt upgrade in #16); this is the intended fail-closed gate and can recur whenever a new CVE is published, so it is not changed; (3) `d9f75f5`: 21 runs, all `Dependency verification failed ... graalvm-reachability-metadata-0.11.5-repository.zip` on all three native runners. The checksum was added by `7c29453`, so that immutable source can never build; (4) Sonar/validate: Tailscale 403 and `EAI_AGAIN` DNS (Nov 6, environment), a quality gate failure (Nov 6, fixed in #17) and the flaky `UserManagementIntegrationTest.listSearchesFiltersAndPages` (Nov 13, fixed by `7b79a59`); the last three pushes to `main` pass; (5) one `setup-graalvm` download failure (transient, self-healed by the retry).
- Decision: `RELEASE_FLOOR` moves from `d9f75f5` to `7c29453` (an explicit, reviewable exclusion of the one commit that cannot build), and reconcile retries use exponential backoff by failure count (6h doubling, 7-day cap; cancelled runs excluded). Rejected: a hard attempt cap, because `7c29453` already has 21 failed attempts from the version bug and would be abandoned right when it became fixable.
- Decision: Trivy pinned to v0.76.2 (latest release, published 2026-11-05) through the action `version:` input in `ci.yaml` and `release.yaml` and the `aquasec/trivy:0.76.2` image in `publish.py` (multi-arch tag verified on Docker Hub). `aquasecurity/trivy-action` v0.36.0 is already the latest release and its pinned SHA `ed142fd` matches the tag, so it is unchanged. Previously the action used its default v0.70.0 and the image scan used 0.67.2, so the two scans were on different versions. Verified locally: `aquasec/trivy:0.76.2 fs --severity HIGH,CRITICAL` on a clean `git archive HEAD` export exits 0 (the report lists nothing as scanned because the repository tracks no lockfile or manifest Trivy recognises, so this source scan has low detection value; the image scan is the real gate). A scan of the live working tree timed out on the Windows bind mount and is not evidence. Not verified: the image scan and the action run with v0.76.2 have not executed in CI yet; a new Trivy release can report findings the old one did not, which would fail the first source scan or image publication (fail-closed by design).
- Not verified: the backoff and floor change only run on `main` (the reconcile workflow checks out `main`); first real proof is the next scheduled run after merge. `7c29453` will wait up to 7 days for its automatic retry because of its past failures; dispatch `release.yaml -f sha=7c2945334787ca9f28d15bde513de55134fdf4ed` manually after merge.


## Session 2026-11-15: scheduler window, 0.6.3 deploy, duplicate-mod reporting (PRs #49, #50)

- Finding (root cause): the Windows `ModSync Auto` task created by `schtasks /TR` runs the console `modsync.exe` with logon type `Interactive`, so a console window opens on every run. Decision (PR #49, 0.6.3): `auto schedule --platform windows` prints a `Register-ScheduledTask` command with the `S4U` logon type.
- Verified on the Windows host: the task re-registered as `S4U` runs (`LastTaskResult` is the sync result, not a scheduler error). Not verified: that no window appears; the user was asked to watch the 22:36 run.
- Correction (my earlier claim was wrong): registering an `S4U` task needs an elevated session ("Access is denied" otherwise), and `DOMAIN\user` failed with "No mapping between account names and security IDs"; the bare `$env:USERNAME` worked. The 0.6.3 template still prints `DOMAIN\user` and the docs do not mention elevation. Open follow-up: fix the template and docs, or test `conhost.exe --headless modsync.exe auto run --once` as an unelevated alternative (untested).
- Deployment (authorized by the user for host 192.168.68.79, user `athegreat90`, key `C:\Users\alexa\.ssh\id_rsa`, path `/home/athegreat90/docker/modsync/{server,agent}`): upgraded server and agent to `v0.6.3-dev.20261115195620.07b681c` by backing up `.env` (`.env.bak-deploy-063`, `.env.bak-0.6.0`), pinning `MODSYNC_SERVER_IMAGE`/`MODSYNC_AGENT_IMAGE` to `tag@sha256` digests from the release's `release-manifest.json`, then `docker compose --env-file .env -f compose.yaml -f compose.sso.yaml up -d` for the server (the running server uses both compose files; the agent uses `compose.yaml` only). The remote shell is zsh: wrap compose in a function, a variable holding the command is not word-split. Both containers healthy; `/api/v1/info` answers with protocol 1.
- Windows host client (this machine) upgraded by replacing `%LOCALAPPDATA%\ModSyncDeploy\bin\modsync.exe` with the checksum-verified release exe; the previous one is kept as `modsync-prev-backup.exe` next to the versioned copies.
- Finding (root cause) of the failing automatic sync: server manifest revision 4 lists older versions of about 15 mods than the client folder holds, so every install would leave two JARs for one mod and `Installer.requireNoDuplicateMods` refuses after the downloads (`sync apply --dry-run` never reaches it). The guard is correct; the data is stale. Not done: republish the server manifest so it matches the server mods.
- Decision (PR #50, 0.6.4): the refusal throws `DuplicateModsException` (an `IllegalArgumentException`) and the automatic pass reports `Pending` with the message, with no FAILED sync report and the revision unrecorded. Verified: new test `duplicateModRefusalIsPendingNotFailed`, full `:modsync-client:test`, `spotlessKotlinCheck`. Not run locally: the multi-module CI build.
- Convention followed: each fix PR carries a patch bump (same files as the 0.6.2 bump, CHANGELOG heading with the date), squash merge with `(#NN)`, delete the branch, wait for the `validate`, `reconcile-main-releases` and `development-release` runs on `main`.
- Environment: the repo lives under OneDrive, which locks `build/` directories ("Unable to delete directory"). Run Gradle from a copy outside OneDrive; spotless also needs a real git checkout (use a scratch `git worktree`, not a copy without `.git`). Deleting a scratch worktree can fail with "Filename too long" under the scratchpad path.
- Security note: a device `refreshToken` from `~/.modsync/config.json` was printed in the session log by a redaction that missed it; the user may want to revoke that device's credentials.
- User instruction: always record my choices in this file.

## Session 2026-11-15 (cont.): 0.6.4 released and deployed (PR #50)

- Process followed: merged #50 after PR checks passed (squash `208f67a`, branch deleted), waited for `validate`, `reconcile-main-releases` and `development-release` on `main` (all success), then deployed `v0.6.4-dev.20261115212145.208f67a` using the same digest-pinning steps as 0.6.3 (backups `.env.bak-deploy-064` in `server/` and `agent/`).
- Verified: server and agent containers healthy on the new digests, `/api/v1/info` answers protocol 1 with the same control-plane id; Windows `modsync.exe` replaced from the checksum-verified release asset (previous kept as `modsync-prev-backup.exe`), `doctor` and `connection test` pass.
- Verified (the #50 fix on the real host): `auto run --once` now prints `Pending(reason=Installation would leave several files for the same mod: ...)` and exits 0 instead of `Failed(reason=IllegalArgumentException)` and exit 1.
- Not verified: the `ModSync Auto` task showed `LastTaskResult` 1 for the 22:36 run, which used the 0.6.3 exe; the next scheduled run should report 0. The absence of the console window was not confirmed by the user yet.
- Still open: the server manifest (revision 4) is older than the client's mods, so the sync stays pending until it is republished; the 0.6.3 scheduler template still prints `DOMAIN\user` and the docs do not say `S4U` needs elevation.
- TUI upgraded on the Windows host to 0.6.4 (checksum-verified zip) in `%LOCALAPPDATA%\ModSyncDeploy\tui` after confirming no TUI process was running (a running `java.exe` held the folder; the user closed it first). The previous TUI is kept in `ModSyncDeploy\tui-prev`; `MODSYNC_TUI_HOME` already pointed to `tui`. Smoke test through `modsync interactive` passed.

## Session 2026-11-18: client "Sync pending" root cause and auto-publish fix (0.6.5, branch `fix/auto-publish-unidentified-mods`)

- Finding (root cause, verified): the website showed the client `Sync pending` because the server's latest manifest was revision 4 (created 2026-11-02) while the Minecraft server's jars had been updated afterwards (BiomesOPlenty .16, Chunky 1.5.66, jei .113, waystones .3, KotlinLangForge 2.20 and 11 more). `sync plan` against it gives 16 `INSTALL` of the old versions, none blocked; the apply is then refused with `DuplicateModsException` (0.6.4 reports it as pending). The server folder and the Modrinth-app client folder hold identical filenames for all 16, so the client was never wrong and no mod update was needed.
- Finding (root cause, verified in code and on the live page): policy `TRUSTED_AUTO`, but every automatic evaluation since 2026-11-14 ended `REVIEW_REQUIRED` for six files that Modrinth cannot identify (autopickupmod, craftlocator, immersive_aircraft `-local`, immersive_machinery `-local`, regrowth-kotlin, sethome). `decidePublication` required `identified != null` for every file, so one private jar blocked the whole manifest even though an administrator had already classified it and revision 4 listed it as a manual artifact. Classifying files on the page cannot fix this; the page has no Publish button, only Re-evaluate and Classify.
- My earlier suggestion was wrong and I corrected it: a manifest is built from the server's scanned inventory (`ManifestService.preview`), so one cannot publish "the client's versions"; it had to be a republish of the server's own inventory.
- Decision: fix in code, not a manual API publish. `decidePublication` takes the latest manifest's manual artifacts (`url == null`) by exact hash and carries an unidentified file over unchanged when its classification is not `UNKNOWN` (`TRUSTED_AUTO`), or when its hash is approved (`REVIEW_UNKNOWN`). Alternatives rejected: a one-off `POST /api/v1/admin/servers/{id}/publish` with 94 artifacts (does not stop the stall recurring) and trusting any approved unidentified file without a prior publication (a brand-new private jar still needs a human).
- Decision: diagnostic logs only, no persisted format change. Server: evaluation start, one WARN per file that needs review with the reason, decision summary, every recorded outcome. Client: pass outcome with manifest revision and the exception behind a failed pass. The client's pending reason is still not persisted in `auto.json` (changing `AutoSettings` is a persisted-format change); `modsync auto run --once` prints it.
- Decision: version 0.6.4 -> 0.6.5 (patch) on the same files as the 0.6.2 bump, including `scripts/openapi.py` and `scripts/release/*`; CHANGELOG, ARCHITECTURE.md and `docs/architecture/API.md` describe the carry-over rule.
- Verified: `PublicationDecisionTest` 9/9 (three new tests), client `AutoSync*` tests, modrinth tests, `spotlessCheck`, `scripts/release` unittest (20) and `scripts/openapi.py --check` pass, run from a scratch worktree at `C:\Users\alexa\scratch\modsync-wt` (OneDrive locks `build/`).
- Not verified: `PublicationIntegrationTest` could not run (`Could not find a valid Docker environment`; Testcontainers cannot reach the daemon here), so the full evaluate -> preview -> publish path with real carried artifacts has not run. Not committed, pushed or deployed. Whether revision 5 publishes on the live server is unknown until the fix is deployed and Re-evaluate is run.
- Actions taken on the live system (authorized by the user): read-only SSH listing of the server's `mods/` folder and container logs on 192.168.68.79; one click on `Re-evaluate now` (added a history row, outcome unchanged); `sync plan` twice on this machine (rewrote `~/.modsync/manifest-<server>.json` and its `.cached-at`, applied nothing). Opened the site in a browser; the user typed the password, I never entered it.
- Security note: the device `refreshToken` in `~/.modsync/config.json` was printed in this session's log a second time (my redaction pattern missed `refreshToken`); the user may want to revoke that device. The Chrome extension was not connected, so the Playwright browser was used.
- Environment: the agent logs showed `Scan or delivery failed` on 2026-11-17 18:25 from a MariaDB `Record has changed since last read in table 'minecraft_servers'` race while publishing; it recovered after the 19:03 restart and now reports `Unchanged inventory`. Not investigated further.
- Next: open the PR (patch bump, squash merge), wait for `validate`, `reconcile-main-releases`, `development-release`, deploy the server image, click `Re-evaluate now`, confirm revision 5, then rerun `sync plan` / `auto run --once` and expect `UpToDate`.

## Session 2026-11-18 (cont.): clearer client errors (same branch, not committed)

- Request: test the client and make misuse errors clear. Method: ran the installed client against an empty scratch state dir (`MODSYNC_STATE_DIR`) with 16 misuse cases (no command, unknown command, missing options, bad UUID, unknown instance, missing plan file, `doctor` without setup, ...). Finding: usage errors from picocli were fine (exit 2, "Did you mean"), but every runtime failure printed only `Command failed: <ExceptionClass>; check arguments, connectivity and local state`, so `NoSuchFileException` (not set up), `IllegalArgumentException` (which argument?) and a dead server were indistinguishable. Usage text also showed `<arg0>` placeholders.
- Finding: the generic message was deliberate ("logs failures without details"), so the fix must not print arbitrary exception text. `kotlinx.serialization.SerializationException` extends `IllegalArgumentException` and can quote the JSON it failed to decode (`config.json` holds tokens), so it must be handled before the generic `IllegalArgumentException` branch.
- Decision: `describeFailure(ex, configFile)` in `Client.kt` shows only (a) a missing config file as "not set up" with the `setup`/`login` commands, (b) any other missing file by path, (c) connection errors (also when wrapped, up to 8 causes) as "cannot reach the server", (d) the client's own `require`/`check`/`error` messages, with next-step hints for `Login required` and `Instance not registered`; JSON errors and every other exception stay fixed text. Exit codes unchanged. Rejected: printing `ex.message` for everything (leaks response bodies and file content) and changing exit codes.
- Decision: `javaParameters.set(true)` in `build-logic/.../modsync.conventions.gradle.kts` so picocli shows `--instance=<instance>`. It applies to every module's compilation; verified only on the client usage output.
- Verified: new `DescribeFailureTest` (7 tests) and all `modsync-client` tests pass, `spotlessCheck` passes, and the rebuilt client printed the new messages for no config, unreachable server, unknown instance and a disabled auto instance.
- Not verified: the Windows `modsync.exe` native build (`modsync` on PATH) was not rebuilt, so the installed client still prints the old messages until the next release; a plain 401 from a reachable server still shows the `HTTP 401` text only. Not committed.


## Session 2026-11-18 (cont.): 0.6.5 released, deployed and verified (PR #52, squash `5de201a`)

- Process followed: PR #52 needed two follow-up commits because `detekt` `MaxLineLength` (200) failed `validate` twice (client `describeFailure`, then a server log line). Lesson: run `gradlew detekt` for all modules before pushing; `test` and `spotlessCheck` do not cover it. Merged with squash after `frontend`, `integration` and `validate` passed; `reconcile-main-releases` then the `release:` run published `v0.6.5-dev.20261118192909.5de201a6e848d51b90df54be1fdac6ce5c731fdb` (it stays a draft with no assets until the `release:` run ends, about 40 minutes after the merge).
- Deployment (authorized by the user: "when the new version is released, deploy the new version on everything"): verified `SHA256SUMS`, pinned the digests from `release-manifest.json` in `server/.env` and `agent/.env` on 192.168.68.79 (backups `.env.bak-deploy-065`), `docker compose ... up -d` (server with `compose.yaml` + `compose.sso.yaml`, agent with `compose.yaml`); both healthy, `/api/v1/info` protocol 1 with the same control-plane id. Windows host: `modsync.exe` replaced (previous kept as `modsync-prev-backup.exe`, versioned copy added in `bin`), TUI rotated without deleting anything (`tui` -> `tui-prev` (0.6.4), old `tui-prev` (0.5.2) -> `tui-prev-older`). A running `java.exe` was only a Gradle daemon and `javaw.exe` the game; neither used the TUI folder.
- Verified on the live system: the server restart ended the admin session, the user signed in again and clicked `Re-evaluate now`; auto-publish then published revision 5 ("Published automatically", 94 artifacts, 6 manual artifacts carried over, which proves the fix on real data). `sync plan` against r5: 59 KEEP, 28 SKIP, 1 INSTALL (`oreharvester-26.3.0-2.2.jar`, `BOTH_REQUIRED`, approved by the administrator earlier as a new required mod); before it was 16 INSTALL of old versions. `auto run --once` applied r5 (the game was not running), `sync verify` passes, and the website shows the instance `Up to date`, applied 5, missing 0.
- Decision: I ran `auto run --once` myself, which installed `oreharvester` into the Modrinth profile; this is the same thing the scheduled task does under the consented `AUTO_APPROVED_INSTALL` policy.
- Not verified: the root cause of the 2026-11-17 18:25 MariaDB `Record has changed since last read` race is unknown (not seen again); `modsync --version` prints nothing (pre-existing); the `ModSync Auto` scheduled run with the new exe has not happened yet; the `refreshToken` printed earlier in this session was not revoked.
- Housekeeping: `.git/worktrees/modsync-wt*` metadata could not be deleted (permission denied on OneDrive); run `git worktree prune` later. The untracked `.playwright-mcp/` folder is browser-tool output and not part of the repo.

## Session 2026-11-27: Bootstrap 5, AMOLED theme and responsive UI (0.7.0, branch `feat/bootstrap-amoled-responsive-ui`, not committed)

Request: Bootstrap 5 as the layout/component foundation, a selectable AMOLED theme, responsive layout from 320 to 3440 px, version 0.7.0, CHANGELOG and MEMORY. The plan was approved first; the user chose Playwright as a local-only devDependency. Detail lives in `docs/development/FRONTEND.md`; this section records decisions, evidence and gaps.

### Decisions and why

- Decision: Bootstrap 5.3.9 as CSS only (devDependency `bootstrap`; no Bootstrap JS, no Popper). Angular keeps all interactive state (the nav panel toggles `.show` from a signal). Rejected: ng-bootstrap, Material, Tailwind, jQuery (no need), offcanvas with a focus trap (the nav is an in-flow collapse panel, not an overlay, so no trap is required).
- Decision: one Sass map per theme (`styles/themes/_dark.scss`, `_amoled.scss`); the `emit` mixin in `_tokens.scss` writes both `--ms-*` and Bootstrap `--bs-*` variables, so there is one source of truth and a new theme needs no component change. Both themes set `data-bs-theme="dark"`; `data-theme` selects the application theme. This supersedes the old `--ms-*`-only `_tokens.scss`: the `--ms-space-*`, `--ms-radius`, `--ms-touch` and motion tokens were removed because Bootstrap utilities replaced their uses.
- Decision: theme state is a signal in `ThemeService` (root singleton), persisted in `localStorage` (`modsync.theme`), synchronized across tabs with the `storage` event, no server call. `public/theme-init.js` applies the saved theme before first paint as a same-origin script, because the CSP allows only `script-src 'self'`; it is served by the existing `/ui/*.js` allow-list and is not immutable-cached (its name is not hashed), so no backend change was needed. A spec keeps its ids and colours equal to `THEMES`.
- Decision: AMOLED uses `#000000` for page, navigation and cards (no gradient, no shadows) with the requested palette; AMOLED hardware is not auto-detected (no reliable browser signal); no energy saving is claimed (no hardware measurement).
- Decision: added `--ms-border-control` (`#6b6b6b` AMOLED, `#6b7d79` Dark) for input/checkbox/outline boundaries because the requested decorative border `#363636` is about 1.7:1 on black (my calculation; WCAG 1.4.11 needs 3:1). Decorative borders keep `#363636`.
- Decision: the stacked mobile table is kept as `.ms-table-stack` (about 12 lines) because Bootstrap has no equivalent; it preserves the `data-label` pattern and avoids horizontal scroll.
- Finding (CSP): the CSP has no `img-src`, so Bootstrap's embedded `data:` SVGs (select chevron, checkbox/radio marks, switch, validation icons) are blocked. They are disabled in `_bootstrap.scss`; checkboxes, radios and selects use native rendering. Do not enable validation icons or switches without changing the CSP deliberately.
- Finding (budget): unpruned Bootstrap made CSS 156 kB and the initial bundle 427.6 kB (over the 350 kB warning). Pruning utilities, grid gutters/row-cols, forms and theme colours brought CSS to 77.5 kB and the initial total to 348.7 kB, with only about 1.3 kB of headroom to the warning. The budgets in `angular.json` were not changed.
- Finding (honest result): custom SCSS grew from 204 to 322 lines (256 without blank/comment lines) because the theme map, token emission and Bootstrap configuration are new code. What shrank: component SCSS files 2 -> 0, bespoke `.ms-*` classes 14 -> 2. Production CSS rose from 4.41 kB to 77.5 kB raw (1.26 kB to 11.2 kB estimated transfer).
- Finding (defects confirmed on the 0.6.5 build in a browser): 28 px horizontal overflow at 320 px on 6 of 7 pages; the `New account` link underlined and not button-sized; an unstyled bullet list of providers on the Account page. A new theme switcher below the sign-in card caused CLS 0.016 when provider buttons loaded; it was moved above the card (CLS 0) and is pinned by an e2e test.
- Decision: `ng test` has no `@types/node`, so `theme-init.spec.ts` imports the classic script with `vi.resetModules()` plus a dynamic import instead of adding a dependency.
- Rejected: wiring Playwright into CI (new job, browser downloads, larger scanned tree); the user chose local-only.

### Versioning

- 0.6.5 -> 0.7.0 (minor: backward-compatible features, precedent 0.6.0). Updated by file, not by global replace, the 17 references: `CHANGELOG.md`, `RELEASES.md`, `build.gradle.kts`, `docker/agent/Dockerfile` (2 lines), `docker/server/Dockerfile`, `docs/GUIDE.md`, `docs/architecture/openapi.json`, `docs/deployment/README.md`, `frontend/package.json`, `frontend/package-lock.json` (root entries only), `Installer.kt` + `InstallerFailureTest.kt`, `Modrinth.kt` + `ModrinthTest.kt`, `scripts/openapi.py`, `scripts/release/reconcile.py`, `scripts/release/test_reconcile.py`. Historical references untouched. No protocol, API, schema or persisted-format change; the release tag shape stays `v0.7.0-dev.<UTC>.<sha>`.

### Verification actually executed (Windows 11, Node v26.13.1, JDK 25, Chromium via Playwright 1.65.1)

- Baseline (checkout of `main` in a scratch worktree, same commands): `ng build` initial 272.42 kB raw / 75.62 kB transfer, CSS 4.41 kB; `npm run test:coverage` 79 tests, 97.1% lines, 95.99% statements.
- After: `npm run lint` clean; `npm test` 117 tests pass; `npm run test:coverage` 97.24% lines, 96.39% statements; `npm run build` initial 348.74 kB raw / 84.40 kB transfer, no budget warning, no `data:` URL in the CSS.
- Real browser: `npm run test:e2e` (287 mock-server tests plus 7 real-server tests, which are skipped without `E2E_REAL_URL`) passes: no horizontal overflow, no CSP violation, no console error, axe WCAG 2.0/2.1/2.2 A+AA including colour contrast at 320/768/1440 px, for all 7 pages in both themes across 20 viewports (320 to 3440 px, around every Bootstrap breakpoint, landscape phone/tablet); AMOLED paints `rgb(0, 0, 0)` with no gradient; the theme survives a reload and is applied with Angular's JS blocked; switching makes no request; another tab is followed; drawer below `lg` and sidebar from `lg`; 44 px targets; sign-in CLS 0. Sanity check: axe reported `color-contrast` on deliberately low-contrast text and the overflow measure detected an injected 3000 px block, so the checks can fail. The layout-shift regression test was not run against the old placement.
- Before/after performance (local mock server, 4x CPU throttle, no network throttle, median of 9, 390x844): login FCP 212 -> 264 ms, overview FCP 292 -> 272 ms, LCP 368 -> 340 ms; login CLS was 0.016 before the switcher moved and 0 after. The login FCP difference is unexplained (noise or real). No Lighthouse run.
- Real server (requested before committing): ran `modsync-server.jar` against a disposable MariaDB 11 container (removed afterwards) on a free port (18080/18765 are held by Docker-published containers on this machine). `/ui/theme-init.js` is served publicly, `Cache-Control: no-cache`, with the unchanged CSP. `e2e/real-server.spec.ts` (skipped unless `E2E_REAL_URL` is set) passed 7/7: a theme picked before sign-in (AMOLED) survives sign-in, page navigation and sign-out; for both themes at 320/768/1440 px the pages Servers, Users, New account and Account have no overflow, no CSP violation and no axe violation (WCAG A/AA incl. contrast). Screenshots of the real Users page (AMOLED, 390 px) and Servers page (Dark, 1440 px) looked correct. The server and Server-details pages were not exercised on the real server (no server rows exist in the empty database).
- `python scripts/openapi.py --check` OK; `python -m unittest discover -s scripts/release` 39 tests OK.
- Gradle (`python scripts/gradle.py`, the wrapper needs python3): `check detekt --continue` with the frontend built passed everything except `:modsync-server:bootJar`, which failed on this machine only because the git-ignored local `modsync-server/gradle.lockfile` is stale (it lists Thymeleaf and lacks the OAuth2 client). With that file moved aside temporarily, `:modsync-server:bootJar` succeeded and the jar contains `static/ui/theme-init.js` and the hashed stylesheet; the file was restored. A baseline checkout builds bootJar fine. An earlier run with `-PwithoutFrontend` showed 9 UI integration failures only because the UI was not built; with the frontend built, `DashboardIntegrationTest`, `SecurityHeadersIntegrationTest` and `StaticDeliveryIntegrationTest` all pass.
- `npm audit`: 7 moderate (typescript-eslint/minimatch tooling chain), identical before and after; no high or critical.

### Not verified / outstanding

- SonarQube quality gate (the `sonar` job runs only on `main` and needs the tailnet and credentials), Trivy (not installed here), CI itself, Docker image build and deployment compatibility, Lighthouse, screen-reader testing, and the Docker image of the server (the jar itself was run, see below).
- Nothing was committed, pushed, tagged, released or deployed; commits need separate authorization. `.atl/` and `odd/` are untracked as before.
- Risks and debt: only about 1.3 kB of budget headroom remains, so any new Bootstrap partial needs a size check; Bootstrap 5.3 Sass still uses `@import` (deprecation silenced in `angular.json`); Playwright browsers must be installed locally and the suite is not in CI; the header wraps to three rows at 320 px (no overflow, but dense); `ng test` has no coverage threshold.
- Housekeeping: the scratch baseline worktree was unregistered (`git worktree prune`), but its directory under the session scratchpad could not be deleted (path too long) and can be removed by hand; the stale ignored `gradle.lockfile` files are a local environment issue.

## Session 2026-12-01: dependency upgrade, Alpine images, Grype (0.7.1, branch `chore/dependency-upgrade-0.7.1`)

- Request: upgrade Spring Boot and the other dependencies; keep stable versions except Detekt (latest possible); use the latest Alpine and the Java LTS for the Docker images; scan with Grype (install it for the current user if missing). Standing rule from the same session: update `CHANGELOG.md` and the other affected `.md` files in the same change as the code. This is "phase 0" of the approved user-created-mods plan (`C:\Users\alexa\.claude\plans\jaunty-cuddling-ripple-of-140d1788-1082-4c48-a3b7-1964edcda479.md`); nothing of the registry itself is implemented yet.
- Versions chosen (checked against Maven Central, `services.gradle.org` and `npm outdated` on 2026-12-01): Spring Boot 4.2.0 (GA 2026-11-19), Gradle 9.9.3, Testcontainers 2.0.5 (managed by the Boot BOM), BouncyCastle 1.87, JLine 4.7.1, Spotless 8.12.0, Detekt 2.0.0-alpha.7, MariaDB 11.4.14, Angular 22.3.0 and matching frontend tooling. Images: `eclipse-temurin:25.0.5.1_2-jre-alpine-3.24`, `gradle:9.9.3-jdk25-alpine`, `node:24.23.0-alpine3.24`.
- Deliberately not updated: Kotlin 2.4.21 (2.5.0 is only RC2), GraalVM Native Build Tools 0.11.5 (1.x needs the release `native` jobs, as already decided earlier), TypeScript 7 and jsdom 31 (majors), MariaDB image stays Debian-based (no official Alpine variant).
- Findings while upgrading (each fixed or recorded):
  - Detekt alpha.7 added `StringShouldBeRawString` (22 hits, stylistic): disabled in `config/detekt/detekt.yml`.
  - The git-ignored per-module `gradle.lockfile`s pin the old versions locally; builds need `--write-locks` once after a bump. Writes only happen when the build gets far enough, so a failed run can leave them stale.
  - `gradle/verification-metadata.xml` generated on a warm Gradle cache lacked the `.module` checksums of the Spring BOMs; the clean Docker build then failed with "6 artifacts failed verification". Regenerate with an empty `GRADLE_USER_HOME` (`--write-verification-metadata sha256`). The checksums are first-seen values from Maven Central, not independently verified. The final diff of the file against `main` only adds lines (1608, 0 removed, checked 2026-12-03).
  - Spring Boot 4.2 sends relative redirects (`Location: /ui/login`); `UiApiIntegrationTest` (2 tests) caught it. `server.tomcat.use-relative-redirects: false` restores the previous absolute behaviour. The cause was inferred from the behaviour, not confirmed in the Boot release notes.
  - Docker build from the repository directory failed twice with "error from sender: context canceled" (cause not found; the local `.codegraph` database is a suspect). Building from a copy of `git ls-files` worked.
  - A Gradle run that "completed (exit code 0)" in the task notification had actually failed (the notification reports the wrapper, not Gradle); always read `BUILD SUCCESSFUL` from the log.
- Verified: frontend lint, 117 unit tests and production build; full Gradle `check dokkaGenerate bootJar distZip` for all modules except the final re-run was limited to `:modsync-server:check :modsync-server:bootJar` (159 tests, 0 failures, with Testcontainers MariaDB 11.4.14 and Tomcat 11.0.29). Server image (Alpine, hardened `--read-only --cap-drop ALL --no-new-privileges`, 768 MB) started against MariaDB 11.4.14, became healthy, applied Flyway V1-V6 and served `/ui/login` with 200. That container run was done on the image built before the Tomcat pin; the pinned image was only scanned, not started again (the test suite exercises the same embedded Tomcat). Agent image runs and prints help.
- Grype 0.122.1 (installed to `%USERPROFILE%\bin\grype.exe`, zip checksum matched GitHub's published digest): agent image 15 medium (Alpine busybox CVE-2025-60876 and coreutils CVE-2016-2781, CVE-2026-56391, CVE-2026-56392, none with a fix yet), 0 high/critical. Server image: Spring Boot 4.2.0 manages Tomcat 11.0.27 with 2 critical + 6 high + 1 unknown fixed in 11.0.29, so Tomcat is pinned to 11.0.29 in `modsync-server/build.gradle.kts`. After the pin the server image has 1 critical, CVE-2026-133325 (Tomcat cluster TLS 1.3 + TLS-PSK key exchange; affects 11.0.28-11.0.29, fixed in 11.0.30), and the same 15 Alpine mediums. 11.0.30 is not on Maven Central yet (latest 11.0.29, updated 2026-11-14), so it cannot be fixed today. ModSync does not configure Tomcat clustering, so I judge it not exploitable here, but that is an assessment, not a scan result. The scan is therefore NOT clean; re-check when 11.0.30 appears and remove the pin when the Boot BOM catches up.
- Not verified: CI (SonarQube, Trivy, the multi-architecture image build, the release `native` jobs), the production behaviour of the Alpine images on a real deployment (musl vs glibc), `./gradlew check` for every module after the very last change (the other modules were last run in full before the Tomcat pin and the metadata regeneration), and the Angular bundle size warning (350.05 kB against the 350 kB budget).
- Committed and opened as a pull request on 2026-12-03 at the user's request; nothing was merged, tagged, released or deployed. `.atl/` and `odd/` are untracked as before.
- Update 2026-12-03 (staying on Tomcat 11.0.29): the pinned server image was started against a throwaway MariaDB 11.4.14, became healthy, served `/ui/login` with 200 and its jar holds tomcat-embed core/el/websocket 11.0.29. The run used a scratch copy of the compose file (port 18080, `tmpfs` value quoted). The first full all-module `check` was stopped by Claude Code for low system memory; the rerun (`--max-workers=2 --write-locks check`) ended `BUILD SUCCESSFUL`: 365 tests, 1 skipped (`modsync-scanner`), 0 failures. Gradle executed only 4 of 94 tasks (the rest up-to-date or cached), so those test results date from 2026-12-01 on unchanged inputs.
- Open, not fixed, already on `main`: `tmpfs: [/tmp:size=128m,mode=1777]` is split by YAML at the comma, and Docker Compose v5.7.1 refuses it ("mount path must be absolute"). Same pattern in `docker/server/compose.yaml`, `docker/agent/compose.yaml`, `scripts/deploy/server/compose.yml` and `scripts/deploy/agent/compose.yml`. Why earlier deployments were unaffected was not checked.
- Update 2026-12-03: at the user's request the PR commit was split into checksums, frontend and the rest, and force-pushed (identical tree; old commit kept locally as `backup/dependency-upgrade-0.7.1-f858ce0`) so the native review fit its budget. Its two false findings came from reviewing only the last commit; the two real ones (this CVE missing from the CHANGELOG, stale `jline` in the version catalog) are fixed. The review did not finish: gentle-ai 4.2.0 stopped with `corrupted_or_unverifiable_authority` (release notes of 4.5.0 say that is fixed, upstream issue 6086), and the candidate was then declined. CI passed on `2e97860`.

## Session 2026-12-03: 0.7.1 merged and released, compose tmpfs fix (branch `fix/compose-tmpfs-quoting`)

- PR #55 was squash-merged as `fc0f13a`. The `integration` job on `main` first failed with HTTP 429 from Maven Central during the Docker image build; a rerun passed (Sonar quality gate passed) and published `v0.7.1-dev.20261203090958.fc0f13a...`, including the three `native` release builds. Nothing was deployed to a real host.
- Fixed the unquoted `tmpfs` value in the four compose files and added the check to `scripts/check-architecture.py` (seen failing before the fix, passing after).
- Verified: `docker compose config` shows one tmpfs entry for all four files; the agent container is created from `docker/agent/compose.yaml`; the server stack from the unmodified `docker/server/compose.yaml` (local 0.7.1 image, `MODSYNC_BIND_ADDRESS=127.0.0.2` because 8080 on 127.0.0.1 was taken) became healthy and served `/ui/login` with 200. The two `scripts/deploy` stacks were only parsed, not started.

## Session 2026-12-03: user-created mods registry, backend (plan phases 2-3, branch `feat/user-created-mods-registry`)

- 0.7.1 context: PR #56 (compose `tmpfs` fix) was squash-merged as `36add25`; `validate` (Sonar quality gate passed) and `development-release` succeeded and published `v0.7.1-dev.20261203104000.36add25f...`.
- Built: migration V7, `server/usercreated/` (identity, Spring Data JPA persistence, service, `/ui/api/user-created-mods` controller) and a user-created branch in `decidePublication`. Tracking document: `odd/tasks/user-created-mods-registry.md`.
- Decisions: `REVIEW_UNKNOWN` still needs an approval of the exact hash; under `TRUSTED_AUTO` the registration classification wins over a per-file approval and is recorded. A jar declaring no Minecraft range is accepted because the scanner records none for Fabric (`ModMetadataParser.parseFabric`); this differs from the approved plan; the user confirmed it on 2026-12-03. A declared range that excludes the server version, or cannot be ordered, keeps the file in review.
- Not done: Angular screens and bulk registration (phase 4); source-repository fork protection (`source_repository` is stored, never compared); version bump to 0.8.0.
- Verified: `:modsync-server:check` with the frontend built, 173 tests, 0 failures (Testcontainers MariaDB 11.4.14), plus architecture, link and OpenAPI checks. With `-PwithoutFrontend` nine dashboard/static tests fail, which is expected. Not run: other modules (unchanged), CI, a V7 upgrade of a populated V6 database, a real server.
- Native review `review-199b12fcaa4a6c2d` was approved after one correction of two real defects: a classification PATCH approved the last matched hash, which the request never named (a `REVIEW_UNKNOWN` bypass), and a repeat registration with different details returned 200 and dropped them. Editing never approves a file now; a differing or disabled repeat is a 409. One advisory warning about test coverage of approval effects stays listed.
- 2026-12-03, user request: the registry moved from `JdbcTemplate` (the plan's choice, mirroring `PublicationPersistence`) to Spring Data JPA: `UserCreatedEntity` with an element collection of mod ids (`@BatchSize`, not subselect, because search is paged) and `UserCreatedRepository`; the policy-revision bump became `MinecraftServerRepository.bumpPolicyRevision` behind `InventoryService.invalidatePolicy`. `PublicationPersistence` still uses JDBC.

## Session 2026-12-03: registry released; CI rate limit (branch `fix/ci-maven-429`)

- PR #57 (registry backend plus the Spring Data JPA refactor) was squash-merged as `a21d333`. `integration` on `main` failed with HTTP 429 from Maven Central; the rerun passed (Sonar quality gate passed on attempt 1) and published `v0.7.1-dev.20261203123730.a21d333...`, which contains migration V7. Not deployed anywhere by me.
- 429 history: three CI runs with it (2026-11-27 on a pull request, `fc0f13a`, `a21d333`), all in `integration`, the only job whose image builds start with an empty Gradle cache. `plugins.gradle.org` answers Maven Central artifacts with a 303 to `repo.maven.apache.org`, so plugin resolution hits the same limit.
- Decision: optional `MAVEN_MIRROR_URL` (Google's mirror, self-described as not officially supported) in both settings files and Dockerfiles, set only by `distributed.py` for its throwaway images. Rejected: using the mirror for all builds or published images (a new third party in the delivery path); retry with backoff only (cannot leave a throttled shared address).
- Verified: with `repo.maven.apache.org` and `repo1.maven.org` mapped to 127.0.0.1 the agent image build failed without the argument and both image builds succeeded with it, from an empty cache with dependency verification on; `gradle help` without the variable works. Not run locally: `distributed.py` itself (the pull request's `integration` job runs it).

## Session 2026-12-03: user-created mods screens and 0.8.0 (plan phase 4, branch `feat/user-created-mods-ui`)

- PR #58 (CI mirror) was squash-merged as `89e41a6`; `validate` and `development-release` passed first time and published `v0.7.1-dev.20261203135023.89e41a6...`.
- Built: server page states, mark/edit/remove and bulk; "My mods" page; overview counters; `bulk`, `summary`, `sort` and readable refusals in the API; version 0.8.0. "Edit" on the server page links to "My mods" so there is one edit form.
- Not built: the plan's "Modrinth verified", "auto-resolved" and "temporary failure" badges, which need the typed resolution results of phase 5; source-repository fork protection.
- Findings: `text-wrap` does not exist in this app's Bootstrap build, so long badges overflowed phones; fixed with `.ms-table-stack` rules (`td > * { min-width: 0 }`, wrapping badges). Only the Playwright suite (local, not in CI) caught it. The initial bundle is 351.05 kB against the 350 kB warning budget (350.05 kB before).
- The native review of the screens was approved with seven warnings, all fixed in a second commit with tests first: global removal not announced, the mark panel carrying typed values to another file, no 100-file limit in the UI, a stale error and out-of-order search responses on "My mods", and server-page statuses asserted only for one case.

## Session 2026-12-03: 0.8.0 release held by the SonarQube gate (branch `fix/sonar-test-assertions`)

- `sonar` failed on `main` at `f381303` ("QUALITY GATE STATUS: FAILED"); the CI log names no condition. The user's screenshot of the dashboard showed two Blocker issues, "Add at least one assertion to this test case", in `user-created.spec.ts`.
- Sonar runs only after a merge, and Vitest, ESLint and Angular Testing do not require an assertion: `HttpTestingController.expectOne` alone does not count. Give every spec case an explicit `expect`.
- PR #60 was squash-merged as `a16427a`; `validate` passed first time (quality gate PASSED) and reconciliation published `v0.8.0-dev` pre-releases for both `a16427a` and `f381303`. The `f381303` one was published although its own `validate` run failed the gate: backfill does not gate historical commits (the limit noted for 0.4.7). The two commits differ only in a frontend spec and notes.

## Session 2026-12-03: 0.8.0 merged; typed resolution (plan phase 5, branch `feat/typed-resolution`)

- PR #59 was squash-merged as `f381303` and its branch deleted, at the user's request.
- docs.modrinth.com (read 2026-12-03): 300 requests/minute per IP, headers `X-Ratelimit-Limit/Remaining/Reset`, unique User-Agent required, `/version_files` takes sha1/sha512. Unknown-hash behaviour, batch size limit, the 429 status and `Retry-After` are not documented, so the client stays defensive.
- Built: `Resolution` (three variants only; the plan's others are added when something produces them), batched `Modrinth.artifacts`, `ModrinthUnavailable`, per-hash cache with a 10 minute negative TTL, semaphore of 4 instead of `@Synchronized`, outcome `TEMPORARILY_UNAVAILABLE`, preview 503 on outage and 409 (was an unhandled error) for a downloadable artifact Modrinth does not know.
- Not built: automatic retry after an outage (phase 7), verified-identity storage and shadow mode (phase 6), the remaining UI badges. Concurrency of the client is not covered by a test.
- The tests for this phase were written together with the code; no failing run was observed first.
- PR #61 follow-up for review warnings R4-001/R3-001 and R4-003: `Modrinth.artifactResults` isolates a failed dependency lookup to its file, and an interrupt becomes `ModrinthUnavailable` with the flag kept. Both had a failing test first. Still open: no overall preview deadline (R4-002), preview 503/409 untested (R3-002).
- Follow-up to the follow-up: per-file isolation had removed the early stop, so `artifactResults` now stops dependency requests after the first outage (cached and dependency-free files are still identified).

## Session 2026-12-04: public mod knowledge base (plan phase 6, branch `feat/public-mod-knowledge`)

- PR #61 merged as `fb8f2b2`; `validate` on `main` passed including Sonar.
- V8 `public_mod_identity`, written inside `ManifestService.publish`. Verified hashes skip Modrinth in automatic publication and preview. Spring Data JPA, following the 2026-12-03 request for the registry.
- Accepted limits: Modrinth metadata of a verified file (including dependencies) is not refreshed; a file delisted upstream stays verified; no backfill, so a server whose requirements do not change records nothing until it publishes.
- Not stored: mod id aliases (nothing consumes them yet).
- Local builds need Docker Desktop and stall in the Kotlin plugin statistics step (`~/.gradle/kotlin-profile`, about 78,000 files).
- Shadow inheritance: evidence is every server's published classification for a project; one distinct value means `would inherit`, several mean `conflicting`. Enabling it is a later decision, after reading real history. Review of part 1 (`review-b54aa28bb63a96b7`) approved; accepted residual risk: no revocation for a delisted file.
- Independent verifier blocker B1: inline shadow notes pushed file names out of the 1000-character history detail. Fixed with the `publication_history.shadow` column (added in V8, still unreleased). Advisories left open: `verified_at` is publication time; knowledge lookups load every server's rows with the metadata; a failing shadow lookup prevents the history row.
- Review `review-c2717ea187270298` approved. Its warning on the failing shadow lookup is fixed: the review row is written without the note. The other two advisories above stay open.

## Session 2026-12-04: automatic retry after an outage (phase 7)

- The retry state is the publication history itself: no new table or migration. Delay 5 minutes, doubling per consecutive outage, capped at 1 hour, never given up, not configurable.
- Skipped during maintenance: the API chain blocks agents then, and a timer would otherwise be the only writer.
- Limits: an outage that only hits during manifest preview is recorded as `FAILED` and not retried; an unexpected exception during a retry leaves no history row, so that server is tried again each minute.
- Metrics: names and tags are fixed sets, no identifiers. The Modrinth module stays free of Micrometer: it exposes `stats()` and the server publishes it. Manifest preview is not counted in the publication meters (its Modrinth requests are).
- Independent verifier blocker: a retry replaced a manifest published by hand after the outage, because manual publication writes no history row. First fixed by comparing creation times. Open advisories: about 24 history rows a day per server during a permanent outage; the cache hit ratio counts the preview of a publication; one hanging evaluation still delays new snapshots on the single publication thread.
- Review `review-3989a071ec78433b` warnings fixed: comparing times missed a publication made while an attempt was in flight, so the outage row now stores the revision in place and a retry publishes only on top of it (outage rows written before this change carry none and are not retried once a manifest exists). Retries without a history row back off in memory; one pass is queued at a time and ends at the first server still unavailable.

## Session 2026-12-05: remaining resolution badges

- `Temporary failure` is shown per publication: no per-file resolution is stored. `Auto-resolved` is recognised by the approval reason prefix automatic publication writes, so a hand-typed reason starting the same way would match.
- Version 0.9.0 (plan phases 5-7). Merging publishes a `v0.9.0-dev` pre-release; a stable release and the deployment stay separate actions. Optional AI (phase 8) is deferred.
- Manual publication writes no history row, so `Temporary failure` is shown only while the failed attempt's revision is still the manifest revision (review `review-32467b34e650f4ed`).

## Session 2026-12-05: Windows client upgrade to 0.9.0

- User asked to update the ModSync client from GitHub. CLI and TUI on this host went from 0.6.5 to `v0.9.0-dev.20261205120114.4ac135f` (pre-release; no stable release listed), SHA256SUMS verified. Server, agent and mods were not touched.
- Rollback: `ModSyncDeploy\bin\modsync-prev-backup.exe` (now 0.6.5) and `ModSyncDeploy\tui-prev-v0.6.5`.
- Observed: `doctor` and `connection test` pass; the TUI banner starts through `modsync interactive`; `auto status` reports revision 5, `lastOutcome=PENDING` (cause not investigated); `modsync --version` prints nothing.
- Follow-up: the first scheduled `ModSync Auto` run on 0.9.0 returned 0 and reached revision 6 with `lastOutcome=SUCCESS`.

## Session 2026-12-05: 0.9.0 deployed; upgrade guide (branch `docs/upgrade-and-backup`)

- The 0.9.0 development pre-release (`4ac135f`) replaced 0.6.5 in production, server then agent, with images pinned by digest. A database dump and a copy of each `.env` were taken first. Schema went from 6 to 8; both containers were healthy and the server log had no errors.
- Field finding: a file Modrinth does not know stayed in review after being classified `Server only`. Registering it as user-created with that classification published the next revision. The Classify form gives no hint of this (possible UI improvement).
- The external-database dump and restore commands in `docs/USAGE.md` 7.1 were run once against a throwaway `mariadb:11.4.14` without TLS.

## Session 2026-12-05: client command test on 0.9.0

- User asked to test every `modsync` client command, get an OK/FAIL report and a fix prompt; chose sandbox testing for mutating commands. Report and prompt are outside the repo in `C:\Users\alexa\modsync-test-report\`. No fix implemented.
- Main flows (plan, apply, verify, rollback, auto run) passed in the sandbox. Failures: silent `--version` and `auto run --once` with nothing enabled; bare `Failed requirement.` or unclear errors on several bad inputs; `--interval-minutes 0` is checked only after a pass. `auto schedule --platform windows` stays suspect (not re-verified).
- Side effect: one test device was registered on the server.

## Session 2026-12-05: Windows client upgrade to c92097a

- CLI and TUI moved from `v0.9.0-dev...4ac135f` to `v0.9.0-dev.20261205142849.c92097a` (SHA256SUMS verified). Between the two only `CHANGELOG.md` changed among the client-related paths checked, so the client test failures are expected to remain.
- Rollback: `ModSyncDeploy\bin\modsync-prev-backup.exe` (4ac135f) and `ModSyncDeploy\tui-prev-v0.9.0-4ac135f`.
- Later the same day the server alone moved to the `c92097a` development pre-release (Classify form warning), pinned by digest; healthy, schema 8 with no migration. The agent stayed on `4ac135f`.

## Session 2026-12-05: phase 8, hints for unknown mods (branch `feat/mod-suggestions`)

- The user chose "Search + Claude". Suggestions are on demand, not stored and never publish, so there is no migration and resolution is unchanged.
- The official `com.anthropic:anthropic-java` SDK replaces the planned `java.net.http` adapter; a `DiscoveryAdvisor` interface was not added for a single implementation. Default model `claude-haiku-5-5` (first `claude-opus-5-5`; the user chose Haiku before the merge), effort low, 4000 output tokens, refusal fallbacks only for models that accept them (Haiku does not), no tools.
- The daily limit and the remembered answers live in memory. The current SDK sends API keys as `Authorization: Bearer`.
- Tested against a local stub of both services only. No request was ever sent to the real Claude API, so model ids, structured output and fallbacks are unverified against it.
- Review `review-fc1d261e9627aae4` was approved with advisories. Fixed afterwards: unusable billed replies are logged, overlapping asks share one request, one failed search no longer drops the results of the others, and maintenance, the file-name query and the Modrinth 503 have tests. Still open: the failure log has no HTTP status or request id, and a total Modrinth outage also blocks remembered advice. The verifier of those fixes added two: a pick outside the shown list was invisible and a failed search with only unusable hits read as no result (both fixed). Open from it: during a Modrinth outage each of the three searches is retried, so the request is held about three times longer (12 s instead of 4 s measured); a non-retryable search error still fails the whole request.
- Review `review-388995c64f873ef9` of those fixes was approved. Advisories left open: the slower outage above, a partly failed search is neither logged nor marked as partial (also for Ask Claude), and the overlap tests rely on a one second wait.
- Version 0.10.0 (phase 8, the last planned phase). Merging publishes a `v0.10.0-dev` pre-release; a stable release, the deployment and enabling the advisor stay separate actions.
- 0.10.0 was deployed to the user's server from the `f3d81e3` pre-release and the advisor was enabled there with the three compose files; no request had reached the real Claude API at that point.

## Session 2026-12-06: exact match for Find on Modrinth (branch `fix/suggestions-exact-match`)

- Field finding: KotlinLangForge (`klf`, hash known to Modrinth) showed "no likely project" because search by mod id finds nothing and the file name was only used when a jar declares no mod id. Such files stay in review because Modrinth gives no classification; Classify and Approve is the way out.
- `SuggestionService` now asks `Modrinth.identify` for the exact hash first (one candidate, `exactFile = true`, no search, no Claude call); when the mod-id searches find nothing and none failed it searches by file name once. The exact lookup falls through to the old search if Modrinth cannot answer.
- Version 0.10.1, no migration. Merging publishes a `v0.10.1-dev` pre-release; the deployment stays a separate action.

## Session 2026-12-06: client CLI messages (branch `fix/client-cli-messages`)

- Source: field test of the Windows native client at `4ac135f`; ten commands failed with `Failed requirement.`, a raw exception name or a bare `File not found`, or printed nothing.
- Decision: every message is a `require`/`check`/`error` text shown by the existing `describeFailure`; no new error layer, exit codes unchanged. Each item has a test in `CliMessagesTest`, observed red before the fix.
- Decision: `--version` reads `modsync-version.properties`, generated by `processResources` of `modsync-client` from `project.version` (set by `releaseVersion`) and registered in the native-image `resource-config.json`; `VersionProvider` is in `reflect-config.json`. `COMPONENT_VERSION` (protocol compatibility, `0.2.0`) was deliberately not touched.
- Decision: the "no installation to roll back" check lives in the public `Installer.rollback()`, not in `rollbackLocked()`, because `apply` calls `rollbackLocked()` on failure when the journal always exists. `InstallerFailureTest` now expects `IllegalStateException` for a missing journal.
- Decision: version 0.10.2 (patch, no migration), same file set as the 0.10.1 bump, plus `CHANGELOG.md`.
- Open (item 11): `auto schedule --platform windows` is unchanged. It needs confirmation on Windows that registration requires an elevated shell and whether `$env:USERNAME` works where `$env:USERDOMAIN\$env:USERNAME` fails (domain-joined machines may still need the qualified name). Document the elevation requirement afterwards.
- Reported, not implemented: `instances discover` ignores Modrinth App profiles; `sync plan` against an unknown server only says `HTTP 404`; `help` inside `interactive` is rejected.
- Environment: Gradle on this OneDrive checkout fails with "Unable to delete directory ... build"; running with an init script that moves every `buildDirectory` outside OneDrive works. Sonar analyses every Kotlin module (`src/main/kotlin`, JaCoCo) and the Angular code (`frontend/src/app`, LCOV); the line saying only the frontend was analysed was wrong, checked against the server on 2026-12-07.

### 0.10.2 release and deployment (2026-12-06)

- PR #69 (`76be5b9`) broke the release: `resource-config.json` was written with single backslashes (`\Q...\E`), invalid JSON, and all three native jobs failed. The shell tool halves backslashes in heredocs and inline Python; write such files with the editor tool. PR #70 (`c462967`) fixed it and added a test that parses the file. PR CI does not compile the native image, so a native-only break shows up only on `main`.
- Release `v0.10.2-dev.20261206125828.c462967...` published; server digest `sha256:dcc5be17...fdc83`.
- Deployed the server only on 192.168.68.79 (`/home/athegreat90/docker/modsync/server`): `.env` copied to `.env.bak-deploy-0102`, only `MODSYNC_SERVER_IMAGE` changed, recreated with `-f compose.yaml -f compose.sso.yaml -f compose.ai.yaml`. Healthy; Google/GitHub sign-in variables and the Claude advisor (`MODSYNC_AI_*`, non-empty key file) are still set; no ERROR/WARN in the log. The agent stays at v0.9.0 (no agent change). Rollback: restore that `.env` copy and recreate.
- The host `compose.yaml` is a custom variant (external MariaDB over TLS) and intentionally differs from `docker/server/compose.yaml`.
- Windows client on this PC upgraded to `v0.10.2-dev.20261206125828.c462967` (checksum-verified `modsync-windows-x64.exe` and TUI zip from `SHA256SUMS`). Rollback: `ModSyncDeploy\bin\modsync-prev-backup.exe` (0.9.0 `c92097a`) and `ModSyncDeploy\tui-prev-v0.9.0-c92097a`. The 0.10.0 and 0.10.1 builds were never installed on this PC. Smoke test: `--version`, `connection test` against the 0.10.2 server, and the new messages passed; the TUI was not launched.

## Session 2026-12-06: unreadable project of an identified file (branch `fix/suggestions-unreadable-project`, 0.10.3)

- Source: review advisory of 0.10.1. `Modrinth.send` throws `IllegalStateException` for a non-retryable status (404), only 5xx and 429 become `ModrinthUnavailable`, so `SuggestionService.exactFile` let a 404 on `project/{id}` end as a 500.
- Decision: `exactFile` also catches `IllegalStateException` and falls through to the search; the client itself is unchanged because other callers rely on its error contract. The identify outage needs no extra test: it shares the `try` of the project outage.
- Tests: `searchesInsteadWhenTheIdentifiedProjectCannotBeRead` (404 and persistent 503 of the project of an identified hash), observed red (500) before the fix; the stub in `SuggestionIntegrationTest` now sets the status per path.
- Found while bumping: the 0.10.2 `sed` had rewritten `qified` in `frontend/package-lock.json` to 0.10.2 (restored to 0.10.1), and the `User-Agent` strings had stayed at 0.10.1. Bump only lines 3 and 9 of the lockfile and check the diff with `git diff frontend/package-lock.json`.
- Version 0.10.3, no migration. Merging publishes a `v0.10.3-dev` pre-release; the deployment follows the 0.10.2 procedure (server only, three compose files).
- Still open: the Ask Claude path through the app (prompt and response parsing) has never run against the real API, see the 2026-12-06 key check below; no stable release.

### 0.10.3 release and deployment (2026-12-06)

- PR #72 (`5f8f592`) merged after a green `validate`, `integration` and `frontend`; the first Sonar run failed with an HTTP 500 from SonarQube's `new_code_periods/show` (the endpoint answered 200 minutes later), the retry passed the gate. Release `v0.10.3-dev.20261206150122.5f8f592...` published; server digest `sha256:74bb7b27...39f4`.
- Deployed the server only on 192.168.68.79 with the 0.10.2 procedure: `.env` copied to `.env.bak-deploy-0103`, only `MODSYNC_SERVER_IMAGE` changed (tag plus digest), recreated with the three compose files. Healthy, 0 errors and 0 warnings in the log, public login 200, the Anthropic key mounted, `MODSYNC_AI_MODEL=claude-haiku-5-5`, daily limit 50.
- Not verified: the 404 path against the real Modrinth (only the stub of `SuggestionIntegrationTest`). The review's advisory (log when the exact lookup falls back) is not implemented.

### 0.10.3 agent update (2026-12-06)

- Agent on 192.168.68.79 (`/home/athegreat90/docker/modsync/agent`) moved from `v0.9.0-dev.20261205120114.4ac135f...` to `v0.10.3-dev.20261206150122.5f8f592...` (digest `sha256:d6caf844...73c7`): `.env` copied to `.env.bak-deploy-0103`, only `MODSYNC_AGENT_IMAGE` changed (1 line), `docker compose up -d --wait` with an automatic rollback that was not needed. Healthy; the log reports `Unchanged inventory`, so it reached the server; 0 server WARN/ERROR in the next 3 minutes.
- Rollback: restore `.env.bak-deploy-0103` and run `docker compose up -d` in that folder.

### Anthropic key check (2026-12-06)

- One direct request from 192.168.68.79 with the server key (`secrets/anthropic_api_key`, read inside a subshell, never printed; response written to `/dev/shm` and removed): `POST /v1/messages`, model `claude-haiku-5-5`, `max_tokens` 16, "Reply with the single word: ok". HTTP 200, answer `ok`, 18 input and 4 output tokens. So the key, billing and model access work.
- Not covered: the application's own prompt and response parsing. The UI offers Ask Claude only for a file with Modrinth candidates, and none was eligible that day: the files that are neither Modrinth-verified nor user-created are local 26.3 builds (`craftlocator`, `immersive_aircraft`, `immersive_machinery`, `regrowth-kotlin`), for which the Modrinth search (NeoForge, 26.3) returns no hit. The first real use will also be the first `suggestion-advised` audit row.

## Session 2026-12-06: persistent mod classification (branch `fix/persistent-mod-classification`, 0.11.0)

- Source: plan approved by the user for four PRs (persistent classification, client/server correlation, reconciliation and UI, SonarQube multibranch experiment); this is PR 1. The full plan is in the session plan file; the feature document is `odd/tasks/persistent-mod-classification.md`.
- Decision: a server remembers its classification per project (`project_classification`, Flyway V9, additive) so a new file of a decided project inherits it under `TRUSTED_AUTO` without a manifest. Origins in this PR are `ADMIN` and `MANIFEST`; only an `ADMIN` decision replaces an `ADMIN` row. `classification_overrides.source` (`ADMIN`, `AUTO`, `USER_CREATED`) records who approved a hash; earlier rows are classified from their reason text.
- Decision: `decidePublication` now returns the approvals inside `ReviewRequired` too; `InventoryService.approveAutomatically` records them in one transaction under the server row lock, keeps an existing approval unless `replace` is set (user-created registrations), and drops them when the evaluated snapshot is no longer the accepted one. `classify` takes the same lock, so an administrator's approval is never overwritten by an evaluation that read the approvals earlier.
- Decision: `temporary` is true when any file is unavailable, so an outage is retried although another file needs review (it used to need all files unavailable). `knowledge.recordVerified` runs after a successful preview and before the skip/publish branch, so a server-only update (`SKIPPED_NO_CHANGE`) is remembered.
- Deviations from the plan: no separate `ClassificationResolver` class yet (the precedence still lives in `publicVerdict`, with the stored project decisions merged into `trustedProjects`); it arrives with the provider and observation evidence of PR 2. The `unresolved` history column and `evidence_digest` are left for PR 3, and `project_classification` has no loader or Minecraft version columns until something reads them.
- Tests: new cases in `PublicationDecisionTest`, `PublicationIntegrationTest` (inheritance without a manifest, partial approvals, mixed outage, server-only update remembered, administrator approval, approval fencing, no replacement of an `ADMIN` decision) and `UpgradeMigrationTest` (V8 to V9 backfill); three existing tests changed meaning (`temporaryFailureIsNotUnknown`, the user-created approval now carries `replaces`, the fixture accepts its snapshot).
- Verified: `:modsync-server:test` 239 tests, 230 pass; the 9 failures are the frontend-delivery tests (`DashboardIntegrationTest` 4, `SecurityHeadersIntegrationTest` 1, `StaticDeliveryIntegrationTest` 4) that answer 404 for `/ui/index.html` because the run used `-PwithoutFrontend`; not rerun with the frontend. `detekt`, `spotlessCheck`, `check-architecture.py`, `openapi.py --check` and the release script tests pass.
- Environment: Gradle on this OneDrive checkout needs `-I <init script>` that sets every `layout.buildDirectory` to `C:/Users/alexa/gradle-build/modsync/...`, a `python3.exe` copy first on `PATH` (the Windows Store alias fails inside the build), and `--no-daemon` runs of the server tests take 10 to 27 minutes.
- Not verified: Sonar analysis and quality gate (to run before the push), the migration against a copy of the real database, the behaviour against real Modrinth.
- Open: PR 2 to PR 4 of the plan; the `MEMORY.md` line saying Kotlin is not covered by Sonar is wrong (the convention plugin configures it) and is corrected in PR 4.

## Session 2026-12-06: mod side classification (branch `feature/mod-side-classification`, 0.12.0)

- Source: PR 2 of the four-PR plan approved by the user; feature document `odd/tasks/mod-side-classification.md`. Built on 0.11.0 (PR #76, `3322e81`), whose main CI first failed on a Maven plugin-portal 429 and passed on `gh run rerun --failed`.
- Decision: under `TRUSTED_AUTO`, an identified file with no approval of its hash and no stored decision for its project is classified from Modrinth's `client_side`/`server_side` (`ProviderEnvironment.classification()` in the domain, table pinned by `ProviderEnvironmentTest`), else from client observation (`observedOnClients`: unmanaged installs by at least `max(2, 50 %)` of the clients with the server's Minecraft version and loader and an inventory at most 24 h old; offline clients still count, `managed` installs never do, absence is never evidence). The result is an AUTO approval plus a remembered project (origin `PROVIDER` or `OBSERVED`, no migration: the column is VARCHAR(16)).
- Decision: a provider outage keeps the file waiting (`UNAVAILABLE`, retried) even when clients installed the file; observation never replaces a late answer. `REVIEW_UNKNOWN` and `MANUAL` never infer and never ask the provider.
- Decision: one `project/{id}` read per undecided project (the Modrinth client caches it an hour), no `projects?ids=` batch endpoint; after the first outage the remaining projects are not asked. Seams: `EnvironmentLookup` (Modrinth-backed `ModrinthEnvironmentLookup`) and `InstallationObservations` (`ClientInstallationObservations`), both constructor parameters of `AutoPublicationService`.
- Deviations from the plan: no `ClassificationResolver` class (the precedence stays in `publicVerdict`, with `inferredVerdict` for the new evidence); no conflict status or metric; observation is by exact hash, not by project, and ignores the client profile; an `OBSERVED` row is not upgraded by a later provider answer.
- Tests: `PublicationIntegrationTest` was over detekt's class size after the new cases, so its fixture moved to `PublicationFixture` and the inference cases to `InferenceIntegrationTest`; new `ClientObservationsTest`, `ProviderEnvironmentTest`, cases in `PublicationDecisionTest` and `ModrinthTest`.
- Verified locally: domain 32, modrinth 13, server focused classes (`ClientObservationsTest` 4, `PublicationDecisionTest` 17, `PublicationIntegrationTest` 33, `InferenceIntegrationTest` 7) green; `detekt`, `spotlessCheck`, `check-architecture.py`, `openapi.py --check`, release script tests pass. Each Gradle run of the server takes 8 to 12 minutes here.
- Not verified: the full server suite and Sonar analysis (to run before the push), real Modrinth `client_side`/`server_side` values, behaviour with real client inventories.

## Session 2026-12-07: automatic classification reconciliation (branch `feature/automatic-classification-reconciliation`, 0.13.0)

- Source: PR 3 of the four-PR plan, after PRs #76 (0.11.0) and #77 (0.12.0) were merged; the user merged #77 and asked to continue. main CI for #77 (`f6c1f55`) was green.
- Decision: `AutoPublicationService.requestReevaluation(serverId)` evaluates the accepted snapshot on the single publication thread, merging requests per server (a concurrent set), skipped during maintenance. Triggers: admin classify (both `PUT .../classification` endpoints), `reconcileAtStartup` (`ApplicationReadyEvent`, every server whose newest outcome is REVIEW_REQUIRED) and `onClientEvidenceChanged` (from `ClientInventoryService.report`, after commit, only when the instance's unmanaged hash set changed and only for a TRUSTED_AUTO server whose newest outcome is REVIEW_REQUIRED). No `evidence_digest` column: the unmanaged set before and after the report is compared directly. Publishing a manifest only changes managed installs, so nothing loops.
- Bug found and fixed on the way: `trusted` was built from stored project rows only, and the ADMIN row of a project was written at the end of the evaluation, so an administrator's approval decided the project's other files one evaluation late. `administratorDecisions` now adds the approvals of this snapshot's files before deciding.
- Decision: V10 adds `publication_history.unresolved` (JSON object file name to NEEDS_REVIEW or PENDING_PROVIDER). `DashboardService` reads it for the newest evaluation of the accepted snapshot: `EntryRow.reviewState` (APPROVED, NEEDS_REVIEW, PENDING_PROVIDER, AWAITING_EVALUATION), `ServerPage.unreviewed` now counts NEEDS_REVIEW only and `ServerPage.pending` is new. One extra query only when the policy is not MANUAL and a file has no approval.
- Test lesson: `InventoryService` built by hand has no `@Transactional` proxy, so anything run off the test thread (the publication executor) failed with "No active transaction"; `PublicationFixture` now wraps it in a `ProxyFactory` with `TransactionInterceptor`, like production.
- Not done on purpose: no per-project (instead of per-file) status in the UI, no metrics beyond the existing counters, no cross-server inheritance.
- Verified so far: frontend lint and 149 tests pass; server classes in progress (see the PR).
- Not verified: behaviour on a real database with existing reviews, the migration on a copy of the real database.

## Session 2026-12-07: SonarQube multibranch audit (branch `experiment/sonarqube-multibranch`, PR 4, read-only)

- Source: the user authorized read-only calls to `sonarqube.alexandermora.de` with `SONAR_TOKEN` for the PR 4 audit; nothing was written to the server.
- Verified: server 26.11.0.134175 (not 26.10); project `athegreat90_minecraft-modsync` holds only branch `main`; 122 files, kotlin 6475 / ts 1365 / web 880 lines, coverage 88.9 %; the gate has three conditions on new code (new coverage < 80, new duplication > 3, new violations > 0), contrary to the earlier doc claiming none; the token cannot call `api/qualitygates/get_by_project` or the components tree by directory (insufficient privileges).
- Discovery: the plugin `communityBranchPlugin` 26.11.0 (Michael Clarke) is already installed, version-matched to the server. The earlier plan assumed no compatible plugin existed; that assumption was wrong. Whether its JVM agents are wired and branch analysis works is NOT verified.
- Decision: no branch or pull-request analysis was run, because it would create a branch on the production project (a write). A safe test needs a disposable project key, a separate least-privilege token and a separate Tailscale identity (the current one trusts only `refs/heads/main`); those are the user's decisions.
- Outcome label so far: `NOT_TESTED_BLOCKED` for the functional test, with the audit finished. Docs corrected: SONARQUBE.md, ARCHITECTURE.md (scanner 7.6), the wrong MEMORY.md line about frontend-only analysis.

## Session 2026-12-07: SonarQube pull request analysis, experiment and permanent integration (PR 4)

- Experiment (disposable project `athegreat90_minecraft-modsync_multibranch_test`, environment `sonar-experiment`, tag `tag:ci-sonar`; branches, draft PR #80 and workflow deleted afterwards). PASS, read from SonarQube and not from the scanner: login over Tailscale, baseline as `main`, two independent branches, branch gate FAILED on two deliberate violations (`kotlin:S1145`, `kotlin:S1764`) and PASSED after removing them, pull request analysis (key 80, base `main`, analysed commit = PR head), Kotlin and Angular coverage identical to production (88.9-89.0 %), production project unchanged throughout. SKIPPED, not run: updated PR commit, fork PR, Dependabot PR, missing token, SonarQube down, concurrent scans, a PR whose gate fails (the gate failure was proved on a branch).
- Lessons: (1) GitHub's OIDC subject for this repository contains numeric ids (`repo:athegreat90@6455700/minecraft-modsync@1441291993:environment:<name>`); a subject without them gives Tailscale a generic 403. (2) The scanner detects the branch name from GitHub's environment, so name it explicitly. (3) A branch analysis without `sonar.newCode.referenceBranch` has no new code, so the new-code gate conditions pass vacuously. (4) Report processing took 177-510 s on the server (production about 240 s), so the 300 s gate timeout was too tight; the first run of the second branch failed on it. (5) The environment needs `refs/pull/*/merge` as deployment branch, and its required reviewer gates every job of it. (6) The default Kotlin profile has 54 rules; "unused variable" is not active. (7) A push scan and a PR scan of the same commit duplicate the work. (8) The analysis token cannot read gates, CE activity or health.
- Decision (user, 2026-12-07): make it permanent and remove SonarQube from the main pipeline, keeping it for pull requests only. `ci.yaml` lost its `sonar` job; `sonar-pull-request.yaml` scans same-repository, non-draft, non-Dependabot PRs in the production project (environment `sonar-trusted`: PR refs only, reviewer approval; tag `tag:ci-sonar`; gate wait 900 s; one scan per PR). Consequence the user accepted: releases no longer wait for a quality gate, and the production project's `main` branch is not refreshed any more. `scripts/repository/test_workflow_policy.py` pins release isolation (reconcile only follows `validate` on `main`, release is manual-only, no `pull_request_target`, main pipeline has no Sonar, the PR scan has no schedule/push/workflow_run, no `tag:ci` or main credentials).
- Open: the user creates the `tag:ci-sonar` credential for subject `...:environment:sonar-trusted` and the environment secrets `TS_SONAR_OAUTH_CLIENT_ID`, `TS_SONAR_AUDIENCE`, `SONAR_TOKEN`; until then the PR is a draft (drafts are skipped). The server's Watchtower can update the unpinned `:latest` plugin image on its own (no server change made, user decision pending). Not verified: the permanent workflow itself, until its first approved run on a real PR.

## Session 2026-12-07: loading states for the Angular UI (branch `feature/angular-loading-states`, 0.14.0)

- Source: the user asked for consistent, accessible loading feedback on every action; plan approved, default timeout confirmed as 30 s.
- Decision: extend `runCommand` instead of a new mechanism. `CommandState` (signals: idle/pending/success/error) refuses a second run while pending, applies `timeout(30 s)`, never retries (the commands change data), and releases on success, failure, timeout and `DestroyRef`. `CommandStates.for(key)` gives each action and row its own state, so there is no page-wide "loading" flag. Rejected: an HTTP interceptor counter (it is exactly that global flag) and a wrapper component (it would break the existing `btn` markup and tests).
- Decision: `button[msLoading]` is a component with an attribute selector (a directive cannot render the spinner), so the lint rule `component-selector` is disabled on that one line with the reason. It takes over `[disabled]` so the caller's own reason and the pending state combine.
- Lesson: the first version kept the pending label in the DOM to hold the width; that put both labels in `textContent` and broke 16 existing text-based test lookups, and it would have polluted the accessible name. Now the width is reserved by `::after { content: attr(data-pending) }` and the pending label exists only while pending.
- Lesson (real browser): while busy the accessible name is "Evaluating…", so a locator by the idle name stops matching; Playwright locators match both names.
- Native `<form method="post">` buttons (Sign in, Sign out) cannot be tracked through HTTP: they set a signal on `(submit)` and reset it on `window:pageshow`, because a page restored from the bfcache would otherwise stay disabled.
- Suggestions panel keeps its own `busy` state (two buttons share one lookup per file) with a `kind` field so only the pressed button spins; it now also times out and unsubscribes on destroy.
- Not done on purpose: no skeletons for the initial page loads (the existing `role="status"` text stays; audit F-22 is not re-measured), no polling exists so no background-refresh handling was needed, Previous/Next pagination buttons are not spinner-marked because they only slice a list already loaded (server page) or the list reload is covered by the search state.
- Known trade-off: a button that is disabled while focused can lose focus in some browsers; the confirm dialog on the user page returns focus to the "ask" button just before it becomes busy.
- Bundle: initial 352.57 kB on `main` to 356.77 kB (+4.2 kB raw, 86.44 kB transfer); the 350 kB warning already fired on `main`, the 500 kB error limit is untouched.
- Verified locally: frontend lint clean; 166 unit tests pass (coverage of the new files: command-state 23/23 lines, run-command 11/11, loading-button 9/9, suggestions 22/22; whole frontend 96.5 % lines); production build passes with the budget warning above; Playwright 339 passed and 7 skipped (the real-server spec, not run).
- Not verified: SonarQube analysis (runs on the pull request via `sonar-pull-request.yaml`), the real-server Playwright spec, behaviour against the real backend, Safari/Firefox, a screen reader announcing the busy state.

## Session 2026-12-08: self-hosted Roboto (branch `feature/self-hosted-roboto`, 0.15.0)

- Source: the user asked for Roboto from self-hosted files only; plan approved.
- Decision: the WOFF2 files live in `frontend/src/styles/fonts/roboto/` and are referenced with `url()` from `_fonts.scss`, not copied from `public/`. Angular then emits `media/roboto-*-<hash>.woff2`, so a year of immutable caching needs no manual versioning.
- Decision: the family is set once (`$font-family-base`, passed to Bootstrap as `$font-family-sans-serif`); no other `font-family` rule.
- Lesson: a Spring resource handler pattern drops everything before its first wildcard segment, so `/ui/media/*...` needs the location `classpath:/static/ui/media/`.
- Lesson: an anonymous request to a protected `/ui` file answers `302` to the sign-in page, not `401`.
- CSP not changed: with no `font-src`, `default-src 'self'` already covers the fonts.
- Measured on the mock server: CLS at most 0.0005 with fonts delayed 300 ms (0 before), so no size-adjusted fallback face; Lighthouse performance medians of three runs 100 to 100 (sign-in) and 84 to 83 (server page, LCP +0.18 s), accessibility 100 before and after.
- Not done on purpose: no italic file (nothing is italic), no preload, manifest project and version ids stay in the text font as before.
- A version bump also touches `scripts/openapi.py`, `scripts/release/reconcile.py` (and its test) and the `Minecraft-ModSync/<version>` User-Agent in `Installer.kt` and `Modrinth.kt` (and their tests).
- Verified locally: lint; 166 unit tests; Playwright 347 passed and 7 skipped (the real-server spec, not run); `check` and `bootJar`; server image built and run against MariaDB (both fonts 200, `font/woff2`, immutable, SHA-256 equal to the committed files; traversal probes 400/302/404); SonarQube branch analysis gate OK (0 new issues, 100 % new coverage); independent verification with no blockers.
- Seen once: `ApiFlowIntegrationTest.snapshotValidation()` got 401 from `/api/v1/enroll` in one full run; it passed alone and in the next full run, and this change does not touch `/api`. Cause not investigated.
- Not verified: Safari/Firefox, the real-server Playwright spec, an air-gapped host (the browser tests only prove that no request leaves the origin).

## Session 2026-12-09: CI/CD optimization & zero-approval SonarQube (branch `ci/optimize-pipeline-sonar`, 0.15.1)

- Verified pre-optimization baseline from GitHub Actions runs & API:
  - Pre-migration Sonar `47889824244`: `18m 28s` wall (`67s` approval, `~399s` Gradle/tests, `590s` `:sonar` with `145s` QG wait).
  - Post-migration Sonar `48139014837`: `10m 13s` wall (`69s` approval, `20s` npm/lcov, `437s` duplicated Gradle/buildFrontend/tests/JaCoCo, `52s` `:sonar` with `5.4s` QG wait).
  - PR validation `48139014794`: `10m 28s` wall (`validate` `625s`, `frontend` `35s`, `integration` `383s`), `17m 23s` runner-min.
  - Main validation `48141144674`: `10m 34s` wall (`validate` `630s` incl. `330s` `:modsync-server:test`, all 7 Python checks `1.0s` total; `integration` `575s` incl. `496s` uncached Docker/Gradle builds; `frontend` `26s`), `20m 31s` runner-min.
  - Reconcile `48143238031`: `18m 41s` wall (`1091s` downloading 61 releases / 915 assets = 20,304 MiB sequentially + 122 `docker buildx imagetools inspect` calls). All 915 assets carry GitHub `asset.digest` (`sha256:...`).
  - Release `47920716608`: `16m 52s` wall, `37m 07s` runner-min (`publish` `418s`: server/agent uncached Docker/Gradle rebuilds, 2× 1.1 GB Trivy DB downloads `51s`, 2× 375 MiB `verify_complete` downloads `80s`).
  - Actions cache usage was `9.60 GiB / 10.0 GiB` (279 entries); `main` had no branch protection (`HTTP 404`); `sonar-trusted` had `refs/pull/*/merge` + required reviewer `athegreat90`.
- Decisions and why:
  - **Reconciliation (`scripts/release/state.py`, `reconcile.py`, `reconcile.yaml`):** Verify releases via API `asset.digest` + manifest/`SHA256SUMS` (falling back to asset download only when `digest` is absent), resolve tags in bulk via `git show-ref --tags -d`, check GHCR digests directly via Registry v2 HTTP `HEAD` (`GhcrVerifier` with bounded retries and token cache), batch `.github/workflows` tree and version reads via `git cat-file`, parallelize `verify_complete` (`max_workers=8`), and remove Buildx/Docker login from `reconcile.yaml`.
  - **Server tests & Gradle:** `SharedMariaDb` starts one JVM-scoped `MariaDBContainer("mariadb:11.4.14")` (`max_connections=300`) and isolates each of the 19 migrated test classes into its own MariaDB database (`DashboardRoundTripsIntegrationTest` resets `general_log=0` on teardown); `Guard` takes an optional `Clock = Clock.systemUTC()` so `ApiFlowIntegrationTest` advances a `MutableClock` by 61 s instead of sleeping twice across minute boundaries; `scripts/gradle.py` reads `gradle-wrapper.properties` directly; `BuildFrontendTask` is `@CacheableTask` (skipping `npm ci` on cache hits via lockfile SHA-256 marker without caching `node_modules`); `sonar.qualitygate.timeout` is unified at `180`. Configuration cache `--dry-run` failed offline on `:dokkaGeneratePublicationHtml` (`DokkaGeneratePublicationTask.__runtimeClasspath__`), so `org.gradle.configuration-cache` stays off in `gradle.properties`.
  - **CI & release artifact reuse:** `ci.yaml` preserves required check name `validate`, adds PR-only concurrency cancellation, job timeouts, SHA-pinned actions, `cache-cleanup: on-success`, CI `-Xmx3g`, conditional `dokkaGenerate` on non-Kotlin PRs, single `npm run test:coverage` + `sonar-lcov` in `frontend`, and `integration` reusing `integration-dists` via `docker/{server,agent}/Dockerfile` `--target prebuilt` (keeping default source-build stages intact). `release.yaml` & `publish.py` reuse versioned `validate` outputs (`jvm` artifact) when `--target prebuilt` / `--prebuilt-dir` exist (auto-falling back for historical commits), share `$RUNNER_TEMP/trivy-cache` across server/agent scans, and upload release assets concurrently (`max_workers=4`).
  - **Zero-approval SonarQube (`sonar-pull-request.yaml`, `scripts/ci/verify_sonar_run.py`):** Kept separate from `ci.yaml` and moved to `on: workflow_run` (`workflows: [validate]`, `types: [completed]`) executed from `main`. `gate` (unprivileged) verifies PR state, `main` base, same-repo, exact `head_sha`, non-draft, non-Dependabot, and `author_association` before entering `sonar-trusted`; `analyze` validates artifact extensions/symlinks/tree hash, generates `$RUNNER_TEMP/sonar-project.properties`, joins Tailscale (`tag:ci-sonar`, unchanged OIDC subject), runs pinned standalone `sonar-scanner-cli` `8.5.0.16571` (`sha256:62a20007...`, cached `~/.sonar/cache`), and posts `sonar-pull-request` commit status to `PR_HEAD_SHA`. Never executes PR Gradle or npm scripts with secrets.
- Verified locally on `ci/optimize-pipeline-sonar`:
  - `scripts/release` (47 tests), `scripts/repository` (10 tests), `scripts/ci` (4 tests), `scripts/docs` (5 tests), `check-architecture.py`, `openapi.py --check`, `check_links.py`: all pass.
  - `frontend`: `npm run lint` clean, `npm run test:coverage` 166/166 passed (96.52% line coverage).
  - `rhysd/actionlint:latest` on all 4 workflows: 0 errors (only the pre-existing `SC2193` warning in `release.yaml:125`).
  - Gradle (`-I build-dir.init.gradle.kts`, `--offline`): `:modsync-server:spotlessCheck`, `:modsync-server:detekt`, `:modsync-server:compileKotlin`, `:modsync-server:compileTestKotlin`, and 47 tests across `ApiFlowIntegrationTest`, `DashboardRoundTripsIntegrationTest`, `PublicationIntegrationTest`, and `UpgradeMigrationTest` passed against `SharedMariaDb` + Docker Desktop 29.10.1 (`BUILD SUCCESSFUL`). `:modsync-domain:dokkaGenerateModuleHtml` could not run offline due to uncached Dokka runtime jars.
- Pending live CI & post-merge operator action (not executed locally):
  - After merging `ci/optimize-pipeline-sonar` to `main`, update GitHub `sonar-trusted` environment (remove `required_reviewers`, replace `refs/pull/*/merge` with `main` branch policy — see `docs/development/SONARQUBE.md`), optionally delete the 3 unused repository-level secrets (`SONAR_TOKEN`, `TS_AUDIENCE`, `TS_OAUTH_CLIENT_ID`), and collect cold/warm median & p95 CI timings on a live PR (including TypeScript rule parity under standalone `sonar-scanner-cli`), reconcile, and release run.


## Session 2026-12-09 (later): post-implementation CI/CD validation audit (local, uncommitted, on `main` after 0.15.1)

- **F1 CRITICAL, fixed locally:** the real `sonar-inputs` artifact (run `48378919335`) holds `build-logic/**` (glob `**/build/classes/kotlin/main/**`) and `META-INF/*.kotlin_module`; `verify_sonar_run.py validate-artifacts` rejected both (`Disallowed file in sonar-inputs artifact`), so no PR analysis could ever pass. The unit test used a synthetic artifact and missed it. Fix: `ci.yaml` globs now `modsync-*/build/...`, allow-list accepts `.kotlin_module`, new test pins the real layout and `MODULES` == `settings.gradle.kts` includes. Re-run against the real artifact (build-logic removed) generates the properties file.
- **F2 CRITICAL, remote and NOT applied:** `sonar-trusted` still has required reviewer `athegreat90` and the single branch policy `refs/pull/*/merge` (id `69900431`); the `workflow_run` job runs on `refs/heads/main`. The `analyze` job has never run: all `sonar-pull-request` runs since the merge are `gate` + skipped `analyze` (main pushes). The one-time setup in `docs/development/SONARQUBE.md` is the fix; it needs repository-admin action.
- F3 MEDIUM, fixed locally: `reconcile.yaml` `workflow_run` filter `branches: [main]` also matches a fork PR from a branch named `main`, and the tip-validation step is skipped for that event. Now requires `workflow_run.event == 'push'` (policy test pins it). `release.yaml` re-validates anyway, so impact was an early or duplicate dispatch.
- F4 MEDIUM, remote: `main` has no branch protection and no rulesets, so neither `validate` nor `sonar-pull-request` is a required check. Environment secrets for `sonar-trusted` exist; repo-level `SONAR_TOKEN`, `TS_AUDIENCE`, `TS_OAUTH_CLIENT_ID` are stale.
- Verified equal before/after: 496 Kotlin tests, 0 skipped, per-module counts identical (runs `48141144674`, `48382912068`, `48378919335`); frontend 166 tests, 95.05 % statements; JaCoCo XML present for all 10 modules. Local full `check` on Windows: BUILD SUCCESSFUL in 15m41s, 1 skip (`symlink cannot escape mods directory()`, needs Windows symlink privilege). `scripts/backup` fails locally only because `python3` is the Microsoft Store stub; it passes in CI.
- Timings (equivalent revisions, warm Gradle cache): PR validate 10m28s -> 9m04s wall (`544s`), runner time `1043s` -> `569s` (-45 %); main validate 10m34s -> 9m41s; the serial `integration` (`needs: validate`, 144 s) is now on the critical path, so the 5-7 min target is not met. Reconcile 18m41s -> 41 s (-96 %). Release 16m52s -> 11m52s (-30 %); v0.15.1 assets, manifest digests and both multi-arch images (amd64, arm64) verified.
- SonarQube server (read-only API, public URL, token from env): PRs 81-83 analysed, QG OK; `main` 88.9 % coverage, 122 files; no PR 84 analysis exists. Quality Gate failure proof, PR decoration and the cold/warm Sonar timing are NOT TESTED (they need a pushed test branch, forbidden for this audit).
- actionlint (without shellcheck): clean. zizmor 1.33.1 offline: only `dangerous-triggers` (by design: `workflow_run` from `main`, no PR code with credentials), `artipacked` (no `.git` in any artifact) and low `template-injection` on regex-validated outputs. `sha_pinning_required` is `false` at repository level.
- Shipped as 0.15.2 on branch `fix/sonar-artifact-allowlist` (F1 and F3 fixes; F2/F4 remain remote actions).
- 2026-12-09: F2 applied by the owner (`sonar-trusted`: reviewer removed, branch policy `main` id `70255262`). The first PR after it showed `analyze` starting without approval. F1 merged as #85 (0.15.2, release published after one retry of a Maven Central 429).
- Quality Gate failure proof (PR #87, closed unmerged, branch deleted): a 16-line untested probe still passed the gate (ratio conditions are ignored under 20 new lines; the hard-coded password was not flagged by Sonar either); a 93-line probe gave `new_coverage` 0.0 against 80, the scan step failed and `sonar-pull-request` turned `failure`. Sonar kept PR 87 and 86 entries (the token gets 403 on `project_pull_requests/delete`). Positive path (PR #86): `gate` 11 s, `analyze` 67 s, status `success`.
- Audit close-out 2026-12-09 (owner applied, verified read-only): `main` protected with required checks `validate`, `frontend`, `integration` (`strict` false, admins not enforced, no force push or deletion); `sonar-pull-request` deliberately not required because the gate posts no status for drafts, Dependabot or forks; repo-level secrets `SONAR_TOKEN`, `TS_AUDIENCE`, `TS_OAUTH_CLIENT_ID` deleted (the four `sonar-trusted` environment secrets remain); merged branches deleted. Verdict: GO. Not done on purpose: cold-cache comparison (needs deleting Actions caches) and median/p95 timings (single samples).
- 2026-12-10: the two releases that failed on 2026-12-09 (`ef1bd5ca`, `d81c1257`) were retried by the hourly reconcile and published. Causes: (1) latent bug, `rglob('modsync-client-*.zip')` also matched the TUI zip, so the client image sometimes lacked `bin/modsync-client`; fixed with exact selection plus `scripts/integration/test_distributed.py` (now run by `validate`); (2) Maven Central `429` on `build-logic` plugin resolution, mitigated by a transient-only retry loop in `release.yaml`. The undocumented `org.gradle.internal.repository.*` retry properties are not relied on. Reconcile dispatches up to 20 releases at once, which raises the chance of a rate limit.
- 2026-12-10 (later): the #89 retry did not save release `01be34ab` (3 attempts a minute apart, all `429`; nothing published). Decision (user): use the Google Maven mirror as a fallback only. `release.yaml` sets `MAVEN_MIRROR_URL` (the variable both settings files read) from attempt 2 on; attempt 1 stays Central only. This reverses the earlier rule of keeping the mirror out of release builds, accepted because Central stays first, `verify-metadata=true` still checks every artifact and published images are built from the validated jars. The mirror serves the two artifacts that failed (HTTP 200). Policy test `test_release_builds_use_the_maven_mirror_only_after_a_failed_attempt` pins this.
- 2026-12-10 (outcome): PR #90 merged as `f34314a8`; its release (run `48511409563`, 9m21s) published. `native linux-x64` got `429` on attempt 1, logged `Attempt 2 resolves dependencies through the fallback Maven mirror` and passed on attempt 2; `validate`, arm64 and Windows needed no fallback. First live proof that the mirror fallback works. To see how often Central throttles, search release logs for `fallback Maven mirror`.
- 2026-12-10: the pull request Sonar workflow runs `verify_sonar_run.py` from `main`. A new Gradle module must be added to its `MODULES` on `main` first (done for `modsync-curseforge`), or the scan rejects the artifact.

## CurseForge as a second provider (0.16.0, started 2026-12-10)

Decisions approved by the user:

- CurseForge ids are namespaced strings (`curseforge:<id>`), like `user-created:<id>`. No Flyway migration and no protocol bump.
- The server never downloads CurseForge files. The agent computes SHA-1 and the CurseForge fingerprint; identity needs fingerprint, size and SHA-1 to match. The agent's SHA-512 stays the pin.
- CurseForge artifacts have no download URL: players fetch them from the official page. The CDN needs an API key that the terms forbid sharing.
- Ships disabled (`CURSEFORGE_ENABLED=false`). The CurseForge API terms (3.1(e)) forbid saving or caching API data and (3.1) competing products; the user must get permission before enabling it.
- Not verified yet: Minecraft game id 432, class id 6 and a real fingerprint need one live call with an API key. The user's Python updater script is not in this repository.

Status on branch `feature/curseforge-integration`:

- Implemented: agent hashes, shared `ProviderHttp`, `modsync-curseforge`, server identification and verification, suggestions, catalog, metrics, Angular badges and links, client message, docs.
- The local Sonar gate passed before every commit.
- Not run: any call to the real CurseForge API, and a real-browser check of the new badges in the Dark and AMOLED themes.
- The prerequisite for the feature PR (`modsync-curseforge` accepted by `scripts/ci/verify_sonar_run.py` on `main`) was merged as #92.
- 2026-12-10: #93 merged (`88f9a3e`), but `validate` on `main` failed twice on theme specs, so nothing was released. Spec files share one document and `localStorage`: any spec that selects a theme must clean both up in `afterEach` (`user-created.spec.ts` did not).
- 2026-12-10: 0.16.0 deployed (server and agent) with CurseForge enabled. First live check with a real key: game id 432, mods class id 6, and 6 of 6 public mods matched on fingerprint, size and SHA-1; the agent's Kotlin fingerprint gives the same values.
- 0.16.1: CurseForge search needs `sortField=2&sortOrder=desc`, or unrelated projects come first. In a class extending `OncePerRequestFilter`, `logger` is the inherited field, so name a Kotlin logger differently.
- 0.16.2: the client writes no log file and the scheduled task discards its output, so the reason of a pending or failed auto pass is stored in `auto.json` (`lastReason`) and shown by `auto status`. Decision: persist the reason instead of adding a log file.
- 0.16.2: to find why auto sync is pending, run `sync plan` and read the `MANUAL_ACTION_REQUIRED` lines. Comparing the mods folder with the manifest misleads, because the manifest also lists files the client skips.
- 0.16.2: policy `AUTO_APPROVED_INSTALL` leaves every mod update pending; only `AUTO_APPROVED_UPDATE` or `AUTO_ALL_MANAGED` apply updates.
- When IntelliJ locks the `build` folders on Windows, run Gradle with an init script (`-I`) that moves `layout.buildDirectory` outside the repository. The local Sonar run also needs Docker for the server tests.

## Maven 429 resilience and Nexus evaluation (branch ci/nexus-first-dependency-resilience, 2026-12-11)

- `ci.yaml` and `release.yaml` run Gradle through `scripts/ci/gradle_retry.py`: public repositories first, Google mirror on attempts 2-3, retry only for repository download failures. Release copies the helper from `github.sha` so historical SHAs still build. Policy tests pin this.
- Nexus was benchmarked on the LAN and not adopted: ~6 % faster when warm, 30 % slower when cold, and an unreachable Nexus fails the build. Numbers, configuration and rollback: `docs/development/DEPENDENCY_RESOLUTION.md`.
- Pre-existing, unrelated: 2 tests in `scripts/backup` fail on Windows (backslash paths).
- Not verified: a live GitHub Actions run of the new workflows.

## Web mod updates (branch feature/web-mod-updater, 2026-12-11)

- A running Minecraft server holds an exclusive lock on `<world>/session.lock`; a shared lock from another process fails while it runs, and makes a later server start fail with `DirectoryLock$LockException`. Verified with a disposable NeoForge 1.21.1 container. The reader needs access to the world directory (`/data` is `0750` in the itzg image, so it takes the owning group).
- `Files.createTempFile` creates `0600` files. Anything the agent puts into `mods` must stay readable by the Minecraft user, so restore copies the backup under a random name instead.
- The server replaces an agent's capabilities on every heartbeat, so every heartbeat has to carry them.

## Full-feature validation loop (branch fix/full-feature-validation-loop, 2026-12-12)

- Baseline on `b0c8fd1` (0.17.0): `gradlew check` green, 182 frontend unit tests green, 387 Playwright tests green against the mock server.
- Audited by reading, no defect found: Modrinth-to-CurseForge fallback (`ProviderResolvers.kt` asks CurseForge only for hashes Modrinth answered `NotFound`; an outage becomes `TemporarilyUnavailable`), plan binding to the scan digest (`ModUpdatePlans.kt`), journal and restore (`UpdateExecutor.kt`, `ModDirectoryTransaction.kt`), CDN allow-list and archive checks (`downloadMod`), date-plus-version agreement for updates (`selectUpdate`).
- Gap found and closed: no browser test ran the mod updates preview and approve flow, because the mock answers every POST with 204. `frontend/e2e/mod-updates.spec.ts` now covers one request for rapid clicks, stable button size, a refused approval, a preview with problems, axe and no external requests, in Dark and AMOLED.
- Job lifecycle (`ModUpdateJobs.kt`) read in full: fenced claims, transition table, idempotency keys and row locks hold up; no defect. UI endpoints need ADMIN and CSRF (`DashboardSecurity.kt`), agent endpoints need AGENT (`Security.kt`). Gap closed: `ModUpdateIntegrationTest.onlyAdministratorsMayUseTheUpdateApi` pins 403 for a CLIENT account on all nine endpoints.
- Test pitfall: `gradlew check` reports server integration tests as up to date from a cached run when Docker Desktop is stopped; with it stopped they fail with `Could not find a valid Docker environment`. Start it (`docker desktop start`) before trusting a green run. A bearer-less call to `/api/v1/agent/**` from a test returns 426 (protocol header check) before authorization, so it proves nothing about roles.
- Real-server evidence (jar built with `:modsync-server:bootJar`, throwaway MariaDB 11.4.14 container on port 33060, migrations V1-V12 applied, port 18080): `real-server.spec.ts` 7/7 green (CSP clean, axe clean, 320/768/1440 px, Dark and AMOLED). Roboto is the computed font on login and dashboard, `document.fonts.check` is true, `/ui/media/roboto-latin-*.woff2` comes as `font/woff2` with `max-age=31536000, public, immutable`, and no request left the server's origin.
- Not exercised on a real server: the update flow itself, because it needs an enrolled agent with an inventory. Covered by `ModUpdateJobIntegrationTest` (real DB) and the mocked browser spec instead.
- Run recipe: `docker run -d --rm -e MARIADB_ROOT_PASSWORD=x -e MARIADB_DATABASE=modsync -e MARIADB_USER=modsync -e MARIADB_PASSWORD=y -p 33060:3306 mariadb:11.4.14`, then `MODSYNC_DB_URL=jdbc:mariadb://127.0.0.1:33060/modsync MODSYNC_DB_USER=modsync MODSYNC_DB_PASSWORD=y MODSYNC_BOOTSTRAP_PASSWORD_FILE=<file> java -jar modsync-server/build/libs/modsync-server.jar --server.port=18080 --server.servlet.session.cookie.secure=false`, then `E2E_REAL_URL=http://127.0.0.1:18080 E2E_REAL_USER=admin E2E_REAL_PASSWORD=<pw> npx playwright test e2e/real-server.spec.ts` in `frontend`.
- Providers: CurseForge pagination (50 per page, stops at the API limit of 10 000) was already tested. Force refresh was not: `ModrinthTest` and `CurseForgeTest` now assert a cached call makes no request and `fresh = true` makes one. Agent server-running guard (`ServerStoppedGuard.kt`) matches the earlier real NeoForge check; its unit test uses an in-process lock, so only the real-server check proves the cross-process case.
- Loading states (A): every button that sends a request is an `msLoading` button; the plain ones are navigation, cancel or confirm buttons that close their dialog at once (the user-detail confirm closes first and the originating button spins). No gap.
- Auth (C): `LoginThrottleFilter` had no test; `LoginThrottleFilterTest` pins 10 per minute per address, provider callbacks sharing the limit, the minute reset and that other requests are never limited. Known limit, documented in SECURITY.md: the limit is per address, so behind a reverse proxy without `MODSYNC_FORWARD_HEADERS=framework` all users share one bucket and ten failed attempts lock everyone out for a minute.
- 0.17.1 (user report: "Approve and apply" does not work after selecting mods): reproduced in a real browser. The button is disabled unless `jobs.allowed` and `jobs.agentCanUpdate` are both true; the only explanation was in the "Applying updates" card far above the preview, and the disabled primary button looks almost active. Fix: a warning inside the preview (`#approve-blocked`, `aria-describedby` on the button) naming the missing condition. The old unit test checked that the text appeared anywhere on the page, which the top card satisfied; the new ones look inside `#preview`. Most likely causes on a real install: updates not enabled for the server, or the agent not started with `map ... --allow-updates --world <dir>` (capabilities arrive with the heartbeat, so a changed agent needs a heartbeat before the page reflects it). Not verified on the user's host.
- Decision update: 0.17.1 is the first version bump of this branch; the earlier test-only commits ride along.
- Decision: a change that only adds tests does not bump the version; the version moves with the first runtime fix.
- A version bump touches: `build.gradle.kts` snapshot, `frontend/package.json` and lock, `docs/architecture/openapi.json`, `scripts/openapi.py`, `scripts/release/reconcile.py` and its test, and the `Minecraft-ModSync/<version>` User-Agent in `ProviderHttp.kt`, `ModDirectoryTransaction.kt` and their tests (`ModrinthTest.kt`, `InstallerFailureTest.kt`).
- Not verified: anything against real Modrinth or CurseForge, a real Minecraft server, or Docker (not installed on this machine).

### Mod updates page does not follow an applied update (0.17.2)

- Cause (read from code, then reproduced with a failing Playwright test before the fix): the agent rescans and uploads the new inventory before it reports `COMPLETED`, so `ModUpdateService.view` returns `stale = true`, but the table renders the stored check result and nothing re-checks. `requestCheck` is only called from the button. Polling also stops once every job is settled.
- Decision: front end only. `recheckAfterJob` in `mod-updates.ts` runs one non-forced check when a job that was unsettled at the previous load is now `COMPLETED` or `ROLLED_BACK`, the view is stale and no check is running. A job that was already finished when the page opened is left alone (the stale warning and the button stay). A server-side check after `COMPLETED` was rejected: it adds provider traffic nobody asked for and couples `ModUpdateJobs` to `ModUpdateService`.
- Decision: the status of the selected updates lives in an `Update in progress` card above the table (state in words, file count, files replaced) and a `Update pending` badge on the rows, matched by `replacesSha512` of the running job's operations. The history table stays as the record.
- Not verified: the flow against a real agent on a real server; covered by unit tests (188) and `e2e/mod-updates.spec.ts`.

## Native server image: CI baseline (0.17.3, branch chore/ci-baseline)

- Decision: the native server image is optional and additive. It is built by its own workflow after a successful JVM release (`workflow_run` of `development-release`, plus `workflow_dispatch`), never listed in `needs` of `publish`, `ci.yaml` or Sonar, so the existing critical paths cannot grow. The server has no GraalVM support yet, so a local feasibility spike comes before any workflow work.
- Decision: every commit of this work passes Sonar locally, bumps the version, and updates `CHANGELOG.md` and this file. After merge and release, server and agent are deployed to `192.168.68.79` (`/home/athegreat90/docker/modsync`).
- Baseline (successful runs only, wall clock seconds, from `scripts/ci/baseline.py`): `validate` pull_request P50 547 (10 runs), push P50 481 (9); `development-release` P50 576 (16); `sonar-pull-request` P50 16 (20). A release has the critical path version, validate, integration, publish; the native client and agent job (up to the Windows one) runs beside validate.
- Not measured: queue time, step timings (Gradle configuration, Kotlin, Angular), cache hit ratio. The API does not report them reliably, so they are not estimated.
- Not available: the Nexus MCP did not connect and its host sits on the tailnet, unreachable from GitHub runners, so Nexus resolution is not evaluated.

## Native server feasibility (0.18.0, branch chore/ci-baseline)

- Feasibility gate passed locally (Windows, Oracle GraalVM 25): `processAot` and `nativeCompile` work for `modsync-server`; the binary boots in about 1.3 s, Flyway applies 12 migrations, Hibernate starts, `/actuator/health` is `UP`, bootstrap login and `GET /api/v1/devices` succeed. Compile: 2m20 wall clock, 303k reachable methods, peak RSS 11.1 GiB with `-J-Xmx10g` (16.2 GiB uncapped), so the cap is needed for a 16 GB hosted runner.
- Decision: the module's plain `jar` stays disabled (only `bootJar` is published and `*.jar` is uploaded as an artifact), so the native binary takes the compiled classes through `classpath.from(sourceSets.main.get().output)` and sets `mainClass`; without it GraalVM built a shared library.
- Decision: hand-written hints are limited to three observed failures, each a named class: Tomcat 11.0.29 (pinned for CVEs, newer than Boot's hints) reads `AbstractProtocol` by reflection; Micrometer's Tomcat metrics need the `java.lang.management` MXBean data types; kotlin-reflect needs `Parameter.getName`. `--enable-monitoring=jmxserver` was tried first and did not help, so it is not used.
- Decision: no Hibernate build-time bytecode enhancement yet. Not needed to boot or to run the queries exercised; revisit if lazy-loading differences appear.
- Finding: on Windows Flyway logs `Unable to scan location ... (unsupported protocol: resource)` but still validates and applies all 12 migrations. Not yet seen on Linux; the CI smoke check must assert the migration count.
- Not verified: Linux amd64/arm64 compile, the other controllers and the SSO, CurseForge and Claude paths under native, the Angular UI served by the native binary (built with `-PwithoutFrontend`), `-O` level and `--parallelism` timings.

## Native server image workflow (0.19.0, branch chore/ci-baseline)

- Decision (strategy 2 of the brief): `native-server.yaml` starts from a successful `development-release` run (`workflow_run`) or `workflow_dispatch(sha)`. It is not in `needs` of `publish`, so the JVM release critical path is unchanged by construction; a policy test pins that `ci.yaml`, `release.yaml`, `reconcile.yaml` and the Sonar workflow never mention it.
- Decision: a native build runs only when the JVM release is already published (draft is false and the tag points at the exact SHA), and the image is pushed under `pending-<id>`, scanned by digest, and only then tagged `<version>-native`, `native-<id>`, `latest-native`.
- Decision: the input identity (git object ids of server modules, front end, build logic, Gradle metadata, OpenAPI document, packaging files, plus `graalvm-community-25`) excludes the release version. An unchanged identity means no compilation and `latest-native` moves to the existing image. Consequence: a version bump changes `build.gradle.kts`/`openapi.json`, so a bumped release always rebuilds; documentation or CI-only commits do not.
- Limitation: the identity names the GraalVM major (`graalvm-community-25`), not its patch version, so a patch update of the toolchain alone does not rebuild. Accepted for now; pin the version in `setup-graalvm` if this matters.
- Decision: runtime base `debian:trixie-20261123-slim` (glibc 2.41, binary is built on ubuntu-24.04 with 2.39), numeric `USER 10001:10001` so no `RUN` (nothing executes under QEMU), health check through bash `/dev/tcp`. The entrypoint gains a branch for `/app/modsync-server`; the JVM image has no such file.
- Not verified: the workflow has not run yet (needs a merge to `main` and a release); the Linux native compile, the multi-arch push, the Trivy result of the Debian base and the container health check are untested until then. The Dockerfile mechanics (entrypoint, user) were checked locally with a stand-in binary.

## Native plugin only on request (0.19.1)

- Finding (PR #101 `validate`, run 48974267970): applying `org.graalvm.buildtools.native` to `modsync-server` unconditionally made `check` run `processAot`, `compileAotJava` and `collectReachabilityMetadata`, which failed with "Resolution of the configuration ':modsync-agent:detachedConfiguration8' was attempted without an exclusive lock". Local runs passed only because they ran in a different task order. It also broke the zero-regression rule: PR CI and the JVM release would have paid for AOT work.
- Decision: the plugin and its `graalvmNative` block are applied only when `-PnativeServer` is passed; only the native workflow passes it. `--dry-run` of `:modsync-server:check :modsync-server:bootJar` shows no aot/reachability/native task, and `-PnativeServer` brings them back. `test_workflow_policy.py` pins both.
- Lesson: a local green `check` is not evidence for CI when a plugin changes the task graph; compare the graph, and read the PR's `validate` before merging.

## Native workflow trigger (0.19.2)

- Finding: after merging #101 the JVM release for `f3be7b2` succeeded (666 s) but `native-server` never started. `reconcile` dispatches `development-release` with `GITHUB_TOKEN`, and GitHub does not create `workflow_run` events for token-created runs, so the chain only works for releases started by a person.
- Decision: do not add a dispatch step to `release.yaml` (any step after `publish` lengthens the release). `native-server` gets an hourly schedule that picks the newest non-draft development release, so native availability lags the JVM release by up to an hour plus the build. `workflow_run` and `workflow_dispatch(sha)` stay. The first native run was started by hand with `gh workflow run native-server.yaml -f sha=f3be7b208001990be43a31151e551b604807c29b`.

## First real native run (0.19.3)

- Result of `native-server` run 48980373004 (manual dispatch for `f3be7b2`): `version` 19 s; `native` amd64 584 s (Gradle compile of the server 526 s), arm64 712 s (653 s); both smoke tests passed on Linux (health UP, login, authenticated call). The hosted runners (4 vCPU) are about 4 times slower than the 12-core development machine (140 s). `package` failed in the Trivy step, as designed, before any public tag: Debian trixie slim had 53 HIGH findings (unfixed `util-linux`, plus glibc `CVE-2026-136270` fixed in `2.41-12+deb13u6`).
- Decision: base `ubuntu:noble-20261120.1` plus one `RUN apt-get update && apt-get upgrade -y`. Checked locally with the same Trivy 0.76.2: Ubuntu 24.04 alone had 2 HIGH (the glibc CVE, fixed in `2.39-0ubuntu8.13`, not yet in a base image); after the upgrade, none. A RUN under QEMU for arm64 is an OS refresh, not a compilation; it mirrors `apk upgrade` in the JVM image, and the policy test allows exactly that one RUN.
- Rejected: `--ignore-unfixed` (would weaken the scan the JVM image applies); distroless (no shell for the secret-file entrypoint and the health check).
- Not verified: the multi-arch push and the container health status of the published image; they follow on the next successful native run.

## Version bump damaged the lock file (0.19.4)

- Finding (PR #102 `frontend` and `validate`, run 48982436030): bumping 0.19.2 to 0.19.3 with a blanket `sed` over every file containing the old version also rewrote `frontend/package-lock.json` dependency data (`@humanfs/core` 0.19.2, about 130 `^20.19.2` engine ranges), so `npm ci` returned a 404. Earlier bumps were safe only because no dependency happened to share the project version. Audit against the pre-work commit `ede30e1` found no other collateral damage.
- Decision: never bump with a blanket replacement in `package-lock.json`; change lines 3 and 9 only. The other files that carry the version are replaced whole-file, after a `git grep` shows every hit is the project version. 0.19.3 is superseded rather than amended, because the PR is unmerged but history is not rewritten.
- Lesson: after a mechanical bump, diff the lock file; `npm ci --dry-run` catches an unresolvable version without a CI round trip.

## Native SSO regression and the build-time condition rule (0.19.5)

- Finding: after switching production to the native server image, `/ui/api/sso/providers` returned an empty list and no SSO button showed, while password login worked. Cause: `SsoConfiguration` used `@ConditionalOnExpression` on the credentials, and Spring AOT evaluates conditions during the native build, where no credentials exist, so the bean was removed from the image. The JVM image evaluates it at start and was fine. I had tested only health, API login and one API call before promoting the image to production.
- Decision: production went back to the JVM 0.19.4 image at once (saved lines in `.env.bak-native-sso-broken` and `.env.bak-pre-native-0.19.4`). The fix keeps the registry bean unconditional and empty without credentials (`ConfiguredRegistrations`); consumers already treated an empty or absent registry as SSO off.
- Rule: server code must not decide beans with `@Conditional*` or `@Profile`; `scripts/repository/test_native_conditions.py` enforces it. Configuration read through `@Value`, `Environment` or runtime properties is safe.
- Verified: the locally compiled native binary lists both providers, redirects `/oauth2/authorization/github` to GitHub and still signs in with a password.
- Lesson: the native smoke test must cover every runtime-configured feature (SSO, AI, CurseForge) before the image is promoted. Production returns to native only after a release containing this fix passes the same check against the real configuration.

## Automatic sync diagnostics (0.19.6)

- Finding: `auto status` showed `lastOutcome=FAILED reason: IllegalStateException` for the Windows client and the cause could not be recovered. The pass stored only `javaClass.simpleName`, the scheduled task throws its console output away, and the failure did not reproduce later (the same command ended `PENDING`, and the next scheduled run exited 0). Most likely cause, unconfirmed: another `modsync` command held the instance lock at that moment ("Instance is already locked" is an `IllegalStateException`).
- Decision: keep the message in the reason (`failureReason`, one line, 300 characters, local only) and append one line per pass to `auto.log` in the state directory, bounded at 256 KiB by starting over. No log rotation or log level setting was added: a failing unattended pass is rare and one line per pass is enough.
- Privacy: the reason is stored in `auto.json` and `auto.log` on the same computer and is not part of `SyncReport` or the inventory report, so the server never receives it.
- Open item for the user: the instance also stays `PENDING` because the older duplicate `Chunky-NeoForge-1.5.66.jar` needs an explicit `--approve-removal`.

## Automatic mode: approve a duplicate removal, name every blocker (0.19.7)

- Finding: the Windows client stayed `PENDING` for hours. Two things blocked it and only one was shown: the user's own older `Chunky-NeoForge-1.5.66.jar` (the resolver removes an unmanaged older duplicate only after an explicit approval, and automatic mode had no way to give it) and the removal of the older managed `sophisticatedbackpacks` copy, which the consented `AUTO_APPROVED_INSTALL` policy forbids (replacing a managed file is an update).
- Decision 1: `auto approve-removal` stores approved file names in `AutoSettings.approvedRemovals` and passes them to `Resolver.plan`. A planned `QUARANTINE_DUPLICATE` exists only for an approved name, so every automatic policy allows it; the file is moved to a recoverable backup, never deleted.
- Decision 2: the policy semantics are unchanged. `REMOVE_MANAGED` and updates still need `AUTO_ALL_MANAGED` or `AUTO_APPROVED_UPDATE`. The user chose that policy and widening it is theirs to decide, so the pending reason only names the operation and the command.
- Decision 3: re-running `auto enable` forgets approvals, because it is a new consent; `--clear` forgets them without disabling.

## Agent failure logging (0.19.8)

- Finding: the host agent logged three "Update job could not be processed (IllegalStateException)" and three "Scan or delivery failed" warnings at 19:36:14-21, right after its container started at 19:36:12 while the server was being recreated. The transport raised `IllegalStateException("API request failed: HTTP 503")` and only the class name was logged. The retry backoff recovered it by 19:36:37; there was no defect in the retry.
- Decision: a typed `ApiStatusException` (still an `IllegalStateException`, same message) lets `isServerUnavailable` tell a restarting server (IO problems, 502/503/504) from a real refusal. The former is an info line, the latter a warning with the cause. Retry, backoff and the 8-attempt budget are unchanged.
- `failureReason` moved to `modsync-protocol` so the client and the agent describe failures the same way.

## Client reason reaches the server (0.20.0)

- Decision: the server could only show `SYNC_PENDING` or `SYNC_FAILED` without a cause, so an administrator could not tell why a client stood still without opening that machine. The client now sends the stored `lastReason` as an optional `detail` of the inventory report, and the coverage row returns it.
- Contract: both fields are optional with a null default and the wire format ignores unknown keys, so old and new builds interoperate in both directions. Migration V13 adds a nullable `activity_detail VARCHAR(300)`; nothing reads it for decisions.
- Safety: the server never trusts the text. `cleanDetail` maps control characters and white space runs to one space and cuts at 300; the UI renders it with interpolation (escaped), covered by a test that feeds markup.
- Privacy: the reason can contain local file names. It goes only to the user's own server over the authenticated channel and is documented in `docs/USAGE.md`.
- Risk item 1 (migration, persisted format) and item 3 (contract others consume), both additive.

## Trivy Maven 429 (0.20.1, branch fix/trivy-maven-rate-limit-resilience, 2026-12-13)

- Cause: `trivy fs .` reads the JaCoCo agent POM Gradle unpacks under `<module>/build/tmp/.cache/expanded/` and fetches its parent from Central. Run 48985588741 attempt 1 failed; attempt 2 passed.
- Decision: `.github/trivy.yaml` with one mirror target (Google) and no Central target. Verified with the real binaries: any 429 is fatal, even if another target answers; 503/404 fall through to the next target; a sole mirror answering 404/503 silently drops the package (exit 0), same as without a mirror. So no wrapper retry was added: Central is not contacted at all, and a mirror 429 means re-run.
- Release copies `trivy.yaml` to `$RUNNER_TEMP/ci-tools/` before the historical checkout. Nexus not used (tailnet-only, rejected earlier). Trivy raised to v0.77.0 at the user's request.
- Not verified: a live GitHub Actions run (see the PR).

## Standing approval for older duplicates (0.21.0, branch feat/auto-remove-older-duplicates, 2026-12-13)

- Problem: every mod update changed the file name of an unmanaged older duplicate, and `auto approve-removal` approves by name, so each update left the pass pending ("removing it needs your approval").
- Decision: opt-in per instance, not default-on. 0.19.8 deliberately required approval before deleting unmanaged files; a one-time `--always` removes the chore without reversing that. `AutoSettings.autoRemoveOlderDuplicates` (default false) feeds `Resolver.plan(approveAllOlderDuplicates)`.
- Safety: only `DuplicateVerdict.Older` is approved; `Blocked` (newer installed, unknown newest) still stops. The removal is `QUARANTINE_DUPLICATE`, i.e. a recoverable backup, and `SyncPlan.approvedRemovals` records the exact files so `Installer.apply` re-plans identically. `--clear` and a plain re-`enable` reset the flag, like the named approvals.
- Risk item 3 (shared `Resolver.plan` signature and CLI flags), additive with defaults; previous behaviour pinned by tests.

## Online status of clients (0.22.0, branch fix/client-online-status, 2026-12-13)

- Cause of "Offline" for a running PC: the server's online rule is "last accepted inventory report within 15 min" (there is no heartbeat for clients); the Windows scheduler task runs `auto run --once` every 30 min, and the cheap `canSkipFullPass` path returned `UpToDate` without reporting, so reports only happened on a revision change, a changed mods folder or the 24 h full check.
- Decision: keep "online = recent report" (no new endpoint, no schema or wire change). The skip path now sends a check-in through `checkIn` (rescans the mods folder, plans and installs nothing) and deliberately does NOT touch `lastRevision`, `lastFullCheckEpoch` or the fingerprint, otherwise the 24 h full check would never run. `ONLINE_WINDOW` is 90 min (15 min loop, 30 min scheduler, 72 min worst-case backoff).
- Rejected: shortening the scheduler (only fixes one machine); a dedicated heartbeat endpoint (additive API for a value the report already carries; revisit if mods folders get large, the check-in rescan is marked `shortcut:` in `AutoSync.checkIn`); an "offline since" field in `CoverageRow` (API change; the UI shows last seen plus age instead).
- Diagnostics: client logs failed uploads (previously swallowed by `runCatching`) and stores `lastReportAt`/`lastReportResult` in `auto.json` for `auto status`; server logs accepted/ignored reports without file names and "back online after N min".
- Risk item 3 (changes what the server reports as online); additive, previous statuses pinned by tests.

## SELECTs through Spring Data JPA (0.22.1, branch refactor/spring-data-jpa-selects, 2026-12-13)

- Scope: only SELECTs in `modsync-server/src/main`; writes stay `JdbcTemplate`. One commit per file, Sonar gate before each, one PR, one patch bump.
- Decisions: tables without an entity get `@Immutable` read-only mappings; reads that share a transaction with JDBC writes return projections, not managed entities (first-level cache would be stale after a JDBC UPDATE); `FOR UPDATE` becomes `@Lock(PESSIMISTIC_WRITE)` proved by a concurrency test; DB `CURRENT_TIMESTAMP` in auth and observability moves to the injected `Clock`.
- Done: `ServerApplication` user count now `UserRepository.count()` (pinned by a second-start test).
- Done: `/api/v1/info` reads `system_settings` through the new read-only `SystemSetting` entity (`SystemSettingRepository`), pinned by `infoServesTheStoredControlPlaneId`.
- Done: `InventoryEntryRepository.payloadBytes` is HQL `sum(octet_length(e.payload))` (Hibernate supports it, so no native query); a test pins that it counts bytes, not characters. `activeUpdateJobs` follows with the job entity (ModUpdateStore commit).
- Done: `ClientInventoryPersistence` reads go through `ClientInventoryReads` (read-only entities `ClientInstance`, `ClientInstanceInventory`, `ClientInstanceMod`; JPQL constructor expressions into `StoredInstance`/`InstanceMod`). `SELECT ... FOR UPDATE` became `@Lock(PESSIMISTIC_WRITE)` on a scalar query and Hibernate does emit the lock: `theInstanceRowIsLockedUntilTheTransactionEnds` passed before and after. Tests that call `registerAndLock` outside the service now need a transaction (the lock requires one).
- Done: `PublicationPersistence` reads go through `PublicationReads`: read-only `PublicationHistory` entity (append-only table, so entities are safe there), `MinecraftServer.publicationPolicy` mapped `insertable=false, updatable=false`, `serversWithNewest` as a JPQL `h.id = (select max(n.id) ... same server)` (same set as the old `MAX(id) GROUP BY` join, pinned by `PublicationPersistenceTest`). Lesson: Sonar new-code coverage counts the read-only entity classes, which projections never instantiate; each needs a test that loads it.
- Done: `ModUpdateStore` reads go through `ModUpdateReads`. Jobs are rows changed with JDBC in the same transactions as the reads (lockJob -> update -> lockJob), so reads return `UpdateJobRow` projections built by JPQL constructor expressions, never managed entities (no stale first-level cache); `@Immutable` entities exist only to give the queries a mapping. `lockClaimable` keeps the old order (`case when state in (...) then 1 else 0 end desc, leaseUntil, createdAt`) with a `PageRequest.of(0, 1)` instead of `LIMIT 1 FOR UPDATE`; `activeUpdateJobs` is now HQL `count` and the last native query left in `InventoryPersistence` besides the DML ones is gone. Pinned by `theStoreReadsWhatWasWrittenAndHoldsTheJobLockUntilTheTransactionEnds`.
- Done: `Observability` gauges read through `countByRevokedFalse` (agents, devices), `countByEnabledTrue` (user-created) and two HQL queries on `MinecraftServer` (`countStale`, `oldestInventoryAgeSeconds`). Decision that differs from the plan: the freshness maths stay on the DATABASE clock (`current_timestamp - 15 minute`, `(current_timestamp - min(inventoryAt)) by second`), not the injected `Clock`: `inventory_at` is written with the database clock, and comparing it with a JVM instant counted one extra stale server in the first attempt (timezone mismatch). Pinned by `ObservabilityGaugesTest` against a real MariaDB (written on the JDBC code first).
- Done: `Guard` (bearer authentication) reads through `CredentialRepository.findByTokenHashAndKindAndExpiresAtAfter`, `ScannerAgentRepository.existsByIdAndRevokedFalse` and `ClientDeviceRepository.countActive` (JPQL join with the owner, `revoked = false and enabled = true`); same two statements per authenticated request as before. Decision: access-token expiry is now compared with the injected `Clock` instead of the database `CURRENT_TIMESTAMP`; `credentials.expires_at` is always written by the JVM (`AuthService`), so both sides share one clock. Pinned first on the JDBC code by `GuardAuthenticationTest` (live/revoked/unknown agent; live/disabled-owner/revoked/no-device/unknown-device client; expired, refresh-kind, unknown and missing token). Security commit: it gets an independent verifier before the PR.

## 2026-12-17 - Dashboard route parity

Keep explicit Spring shell mappings so unknown API and asset requests retain their own responses. DashboardIntegrationTest checks Angular route literals against real HTTP responses for signed-in and anonymous browsers. The mock frontend server serves the shell for any extensionless path, so direct navigation also needs a real-server browser test.
