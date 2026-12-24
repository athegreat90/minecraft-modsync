# Minecraft ModSync

Self-hosted mod inventory and client reconciliation across three independent hosts.

**Status: JVM and distributed integration validated; not a production release.** GitHub CI has passed compilation, MariaDB tests and the three-host HTTPS/migration/restore fixture on Linux amd64. Final scan ordering is being corrected; native/platform, production security and release gates remain open. See [MEMORY.md](MEMORY.md) for evidence.

- **Host A:** a read-only scanner agent beside existing Crafty-managed storage; outbound HTTPS only.
- **Host B:** Spring Boot API, immutable manifests, user profiles and MariaDB.
- **Host C:** Kotlin/Picocli client, with a separate optional JLine terminal distribution. No Spring, database server or resident client daemon.

One monorepo produces independently deployable artifacts. Minecraft worlds, Crafty configuration and launcher files are never managed by ModSync.

## How it works (30-second version)

```mermaid
flowchart LR
  A["Host A: agent scans mods/ read-only"] -->|"inventory (HTTPS, outbound)"| B["Host B: API + MariaDB"]
  ADM["Administrator"] -->|"classify + publish immutable manifest"| B
  B -->|"manifest"| C["Host C: modsync CLI"]
  C -->|"plan -> verified download -> apply/rollback"| MC[("Minecraft instance mods/")]
```

1. The **agent** hashes every JAR on the server and uploads a complete, fenced inventory.
2. An **administrator** approves a classification per mod and publishes a numbered manifest of exact versions from Modrinth, or from CurseForge when you [enable it](docs/USAGE.md#curseforge-optional) (players download those files themselves).
3. Each player's **client** builds a plan (install/update/keep/remove managed/skip unmanaged), downloads only from the official CDN with SHA-512 and CRC checks, applies atomically with backups, and can roll back.

Want the exact commands? See the [command runbook](docs/USAGE.md). New here? Read the full step-by-step [project guide](docs/GUIDE.md): glossary, module map, auth and sync sequence diagrams, resolver rules, database schema, deployment and CI.

## Build and verification

Install JDK 25, Python 3, network access to Gradle/Maven repositories, and Docker daemon access for Testcontainers. The local environment only supplied Java 26.

```sh
./gradlew check :modsync-server:bootJar :modsync-agent:installDist :modsync-client:installDist :modsync-client-tui:installDist
python3 scripts/check-architecture.py
python3 scripts/openapi.py --check
(cd frontend && npm ci && npm run lint && npm test)   # Angular administration UI (Node 24)
(cd frontend && npm run build && npm run test:e2e)       # optional real-browser checks (Chromium); see docs/development/FRONTEND.md
python3 -m unittest discover -s scripts/release -p 'test_*.py'
python3 scripts/integration/distributed.py
```

`gradlew` currently uses a Python bootstrap with a pinned Gradle distribution checksum. It is **not** the official wrapper JAR; generating and checking in the official wrapper remains a release gate. Windows can use `gradlew.bat`. Do not disable certificate verification to obtain dependencies.

**Windows + OneDrive:** keep the clone outside OneDrive (or exclude it from sync). OneDrive and a stale daemon can lock `build-logic/build`, which fails IDE sync with `Unable to delete directory ... plugin-spec-builders`; fix it with `gradlew --stop`, then delete `build-logic/build`.

Native build: use GraalVM Community 25 and `./gradlew :modsync-client:nativeCompile :modsync-agent:nativeCompile`. Native execution and reflection configuration still need runner verification. JVM distributions provide a fallback.

## Deployment and first sync

1. Deploy Host B using [docker/server/README.md](docker/server/README.md), configure HTTPS and bootstrap the administrator.
2. Obtain `/api/v1/info` through verified HTTPS; record the control-plane UUID independently.
3. Enroll Host A following [docker/agent/README.md](docker/agent/README.md). Explicitly create logical servers and assign local mapping aliases.
4. Review accepted inventory, identify artifacts, approve classifications and publish a validated manifest from the server page of the [administration interface](docs/USAGE.md#publish-a-manifest-by-hand) or through the administrator API. Unknown/private artifacts require a manual policy.
5. On Host C, download the JVM client ZIP and `SHA256SUMS` from a release, verify the checksum, then extract it and run its `bin/modsync-client` launcher (or a verified native `modsync` binary). Follow the [player installation steps](docs/USAGE.md#50-install-the-client-detailed). In the commands below, `modsync` means that verified launcher; it is not on your `PATH` unless you put it there.

```sh
modsync setup --server-url https://modsync.example.net
modsync login --username player
modsync instances discover
modsync instances add game /path/to/game-directory --minecraft-version 1.21.1 --loader neoforge
modsync servers list
modsync sync plan --instance game --server SERVER_UUID --out plan.json   # add --approve-removal FILE to move an older duplicate mod to a backup
modsync sync apply --instance game --plan plan.json --dry-run
modsync sync apply --instance game --plan plan.json
modsync sync verify --instance game
```

Setup prompts for control-plane trust on a console. Automation must supply `--trust-server-id UUID` after independent verification. Close Minecraft before applying or rolling back changes. Explicitly record the actual installed Minecraft/loader versions when adding an instance; provide `--loader-version` when the selected server pins it. Launcher version installation/detection is not automated.

The CLI also supports `config show`, `config set server-url URL`, `connection test`, `mods scan`, `mods list`, `personal list`, `personal import`, `sync cached`, `sync rollback` and `doctor`. Use `--help` within command groups. Extract the separate TUI distribution, then run `modsync interactive --tui-home /path/to/modsync-client-tui` (requires Java 25), or use its `bin/modsync-client-tui` launcher. Add `--include-optional` to `sync plan` to select server optional mods.

Offline scans and diagnostics do not authenticate or claim current synchronization. Online apply always re-authenticates and compares the exact published manifest. Matching pre-existing unmanaged files remain unmanaged.

## Automatic synchronization, inventory and dashboard

Players can opt in per instance with `modsync auto enable` (see [usage](docs/USAGE.md)); the client then installs approved changes only while Minecraft is closed, keeps personal and unmanaged mods, and reports its verified inventory to Host B. Administrators see server mods, client coverage and publication history in the Angular administration interface at `/ui` on Host B (responsive for desktop and phone; sign in with a password, or with Google/GitHub after linking, see the [SSO setup guide](docs/security/SSO_SETUP.md)) and can choose an automatic publication policy per server. They also manage CLIENT accounts at `/ui/users`: create, search, disable or enable, reset a password and revoke sessions or devices. The interface is set in Roboto (SIL OFL 1.1), served by Host B itself, so the font needs no internet access and no font request ever goes to Google (see [provenance](frontend/src/styles/fonts/roboto/README.md)). Quality tooling (Detekt, Spotless, Dokka, JaCoCo, SonarQube) is described in [code quality](docs/development/CODE_QUALITY.md) and [SonarQube](docs/development/SONARQUBE.md).

## Mod updates

The summary counts the entire inventory, even when you filter or change pages. Each installed mod appears in one category. **Not available** means no compatible version, no provider match, or a disabled provider. **Blocked** covers downgrades, stale inventory and unsupported agents. **Could not check** means the result is uncertain, not that no update exists.

The web interface can check each server for compatible mod updates, preview the file changes and, if you opt the server's agent in, apply them with backups and rollback. Agents are read-only by default. Setup: [docker/agent/README.md](docker/agent/README.md#applying-mod-updates-optional).

## Documentation

[**Project guide**](docs/GUIDE.md) · [**Command runbook**](docs/USAGE.md) · [Architecture](ARCHITECTURE.md) · [Distributed topology](DISTRIBUTED_ARCHITECTURE.md) · [Networking](NETWORKING.md) · [Migration](HOST_MIGRATION.md) · [Database](DATABASE.md) · [Docker](DOCKER.md) · [Security](SECURITY.md) · [Release process](RELEASES.md) · [Performance](CLIENT_PERFORMANCE.md) · [Repository strategy](REPOSITORY_STRATEGY.md) · [API](docs/architecture/API.md) · [Kotlin guidelines](docs/development/KOTLIN_GUIDELINES.md) · [Frontend](docs/development/FRONTEND.md) · [SSO setup](docs/security/SSO_SETUP.md)

[Implementation report](IMPLEMENTATION_REPORT.md) covers delivered source, actual checks and remaining release gates.
