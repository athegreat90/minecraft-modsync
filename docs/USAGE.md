# ModSync usage runbook: which command, in which order

This is the hands-on companion to the [project guide](GUIDE.md). The guide explains *how it works*; this file tells you *what to type*.

Conventions:

- Commands are **bash** (Linux/macOS/WSL). Where PowerShell differs, a `PowerShell:` line follows.
- `modsync` means the client launcher `bin/modsync-client` (Windows: `bin\modsync-client.bat`): from a release, set up as in [§5.0](#50-install-the-client-detailed); from a source build, under `modsync-client/build/install/modsync-client/`. `modsync-agent` means `modsync-agent/build/install/modsync-agent/bin/modsync-agent`. Put source builds on your `PATH` or alias them.
- Placeholders: `SERVER_UUID`, `AGENT_UUID`, `CONTROL_PLANE_UUID`, `https://modsync.example.org`.
- The control-plane UUID and server UUIDs are printed by the API; see each step.

## 0. What can I do?

| Role | Where | You can | Main tool |
|---|---|---|---|
| **Administrator** | Host B (+ any machine with the client) | Deploy the API/DB, create users, register Minecraft servers, enroll and assign agents, classify mods, preview and publish manifests, revoke agents/tokens, back up and restore | Docker Compose, `scripts/admin.py`, `modsync` (login only) |
| **Agent operator** | Host A (next to Crafty) | Scan a read-only `mods/` folder and upload the inventory on a schedule | `modsync-agent` |
| **Player** | Host C (your PC) | List servers, preview and apply a mod sync, verify, roll back, import personal mods, update-check | `modsync` |
| **Developer** | Anywhere with JDK 25 | Build, test, run the 3-host fixture | `./gradlew`, `python3 scripts/...` |

Administrators work in the web UI that Host B serves at `https://<host-b>/ui` (see [Administration dashboard](#administration-dashboard)). The same administration is available through the HTTP API, driven by `scripts/admin.py`.

Three kinds of mods have similar names. **User-created** mods are ones you wrote and registered on the server (**Mark as mine**, listed under **My mods**). **Personal** profiles are extra Modrinth projects a player adds on their own PC with `modsync personal import`. **Unmanaged** files are those in a player's `mods` folder that ModSync did not install; a sync never touches them.

```mermaid
flowchart LR
  A[1 Deploy Host B] --> B[2 Admin login]
  B --> C[3 Register server + enrollment token]
  C --> D[4 Host A: setup, register, map, scan]
  D --> E[5 Admin: classify, preview, publish]
  E --> F[6 Player: setup, login, plan, apply]
```

Order matters: nothing can be published until an agent has uploaded an inventory, and players see nothing until a manifest is published.

## 1. Prerequisites and build

Needs JDK 25, Python 3, and Docker (Docker is also used by the tests via Testcontainers).

```bash
./gradlew :modsync-server:bootJar :modsync-agent:installDist :modsync-client:installDist :modsync-client-tui:installDist
```
PowerShell: `.\gradlew.bat :modsync-server:bootJar :modsync-agent:installDist :modsync-client:installDist :modsync-client-tui:installDist`

Outputs: `modsync-agent/build/install/modsync-agent/`, `modsync-client/build/install/modsync-client/`, `modsync-client-tui/build/install/modsync-client-tui/`.
Native binaries (`:modsync-client:nativeCompile`, `:modsync-agent:nativeCompile`) need GraalVM 25 and are **not yet verified** (see `MEMORY.md`).

## 2. Host B: deploy the API and database

Work in `docker/server`. Full reference: [docker/server/README.md](../docker/server/README.md).

1. Create secrets (restrictive umask; files must be readable by UID 10001):
   ```bash
   cd docker/server
   umask 077
   mkdir -p ../../.local/secrets
   for n in db_password db_root_password bootstrap_password; do openssl rand -hex 32 > ../../.local/secrets/$n; done
   ```
2. Create the environment file and set `MODSYNC_SECRETS_DIR` to the **absolute** path of `.local/secrets`:
   ```bash
   cp .env.example .env
   ```
   Other variables: `MODSYNC_BIND_ADDRESS` (default `127.0.0.1`), `MODSYNC_MAINTENANCE`, `MODSYNC_SERVER_IMAGE`.
   PowerShell: `Copy-Item .env.example .env`.
3. Start:
   ```bash
   docker compose --env-file .env -f compose.yaml up -d --build
   docker compose --env-file .env -f compose.yaml ps
   ```
4. Put a TLS reverse proxy in front, forwarding to `127.0.0.1:8080`. Clients and agents require HTTPS ([networking](../NETWORKING.md)).
5. Verify:
   ```bash
   curl -fsS https://modsync.example.org/actuator/health
   curl -fsS https://modsync.example.org/api/v1/info
   ```
   `/api/v1/info` returns `controlPlaneId` — **write it down**; it is the `CONTROL_PLANE_UUID` every client and agent pins.
6. First start creates user `admin` only if no users exist. Its password is the content of `.local/secrets/bootstrap_password`.

### 2.1 Use an existing (external) MariaDB instead of the bundled one

The server needs **MariaDB 11.4.x**. Ask your DBA (or run as root) once; the deploy script only verifies, it never creates anything:

```sql
CREATE DATABASE modsync CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'modsync'@'%' IDENTIFIED BY '<password>';
GRANT ALL PRIVILEGES ON modsync.* TO 'modsync'@'%';
```
Flyway runs migrations at startup, so the user needs DDL rights on that schema.

```bash
scripts/deploy/01-server.zsh --db-host db.example.org --db-password-file ./modsync-db.pw --db-ssl-mode verify-full
```
```powershell
.\scripts\deploy\01-server.ps1 -DbHost db.example.org -DbPasswordFile .\modsync-db.pw -DbSslMode verify-full
```
Without a password file, an existing `secrets/db_password` or a silent prompt is used. The script tests login, version and a create/drop-table probe (skip with `--skip-db-check`), writes `.env`, and starts only `modsync-server`. `localhost` is mapped to `host.docker.internal`.

Manual equivalent (needs Docker Compose >= 2.24), with `MODSYNC_DB_URL`/`MODSYNC_DB_USER` set in `.env`:
```bash
docker compose --env-file .env -f compose.yaml -f compose.external-db.yaml up -d --build modsync-server
```
The `db_password` secret must contain the DB user's password. The bundled-DB backup scripts do not apply; see [7.1](#71-back-up-and-restore-an-external-mariadb).

## 3. Administrator: log in and drive the API

### 3.1 Log in as admin (creates the config file `admin.py` uses)

```bash
modsync --state-dir ~/.modsync-admin setup --server-url https://modsync.example.org --trust-server-id CONTROL_PLANE_UUID
modsync --state-dir ~/.modsync-admin login --username admin --password-file /path/to/bootstrap_password
```
The config is `~/.modsync-admin/config.json`.
PowerShell: use `$HOME\.modsync-admin`.

### 3.2 `scripts/admin.py` pattern

```bash
python scripts/admin.py --config ~/.modsync-admin/config.json \
  --method POST --data request.json --out response.json [--secret-field token] [--ca-file ca.pem] admin/<route>
```

- Responses go to `--out`, never the terminal. `--secret-field token` writes only that field.
- It refuses non-HTTPS endpoints, absolute/`..` paths and a control-plane mismatch.
- Write the JSON request files first (PowerShell: any editor; the examples below are file contents).

### 3.3 Admin operations

| Goal | Method + route | Request body |
|---|---|---|
| Create a player | `POST admin/users` | `{"username":"alex","password":"<16–256 chars>"}` |
| Register a Minecraft server | `POST admin/servers` | `{"name":"survival","minecraftVersion":"1.21.1","loader":"neoforge","loaderVersion":"21.1.172"}` (`loader` defaults to `neoforge`; `loaderVersion` optional) |
| Create enrollment token | `POST admin/enrollments` | `{"ttlSeconds":600}` (60–3600). Use `--secret-field token`. |
| Revoke all open tokens | `POST admin/enrollments/revoke` | none |
| List agents | `GET admin/agents` | none |
| Assign agent to server | `PUT admin/servers/SERVER_UUID/assignment` | `{"agentId":"AGENT_UUID","mapping":"survival"}` (`mapping` = the alias used by `agent map`) |
| Revoke an agent | `POST admin/agents/AGENT_UUID/revoke` | none |
| Read uploaded inventory | `GET admin/servers/SERVER_UUID/inventory` | none |
| Identified mods | `GET admin/servers/SERVER_UUID/identified` | none |
| Classify a mod | `PUT admin/servers/SERVER_UUID/classification` | `{"sha512":"<hex>","classification":"CLIENT_REQUIRED","reason":"needed on client"}` |
| Preview a manifest | `POST admin/servers/SERVER_UUID/preview` | `{"scanId":"<scan>","artifacts":[…]}` |
| Publish | `POST admin/servers/SERVER_UUID/publish` | same as preview |

`classification` values: `SERVER_ONLY`, `CLIENT_REQUIRED`, `CLIENT_OPTIONAL`, `CLIENT_ONLY`, `BOTH_REQUIRED`, `UNKNOWN`.
An `artifacts[]` entry has `projectId, versionId, fileName, sha512, size, url?, minecraftVersions, loaders, classification, dependencies`. Details: [API.md](architecture/API.md).

Examples:

```bash
# Create a server, then print its id from the saved response
echo '{"name":"survival","minecraftVersion":"1.21.1","loader":"neoforge"}' > server.json
python scripts/admin.py --config ~/.modsync-admin/config.json --method POST --data server.json --out server-resp.json admin/servers

# Enrollment token written only to a file (give it to the agent operator)
echo '{"ttlSeconds":600}' > enroll.json
python scripts/admin.py --config ~/.modsync-admin/config.json --method POST --data enroll.json --out enrollment-token --secret-field token admin/enrollments
```

### 3.4 Publish workflow (after the agent has scanned)

These are the API calls for scripts. The dashboard offers the same publication [on the server page](#publish-a-manifest-by-hand).

1. `GET admin/servers/SERVER_UUID/inventory` → note `scanId` and every `sha512`.
2. `GET admin/servers/SERVER_UUID/identified` → see which hashes Modrinth recognised.
3. `PUT …/classification` for **every** scanned hash. Missing classifications block publishing.
4. `POST …/preview` with `scanId` and artifacts; fix reported problems.
5. `POST …/publish` with the same body. Artifacts are rebuilt from Modrinth by hash; manual artifacts have no URL and must match the scan.
6. If publish says the policy or snapshot changed, run preview again.

`GET admin/servers/SERVER_UUID/identified` and `GET mods/PROJECT/updates` ask a mod provider and share a 40-second provider budget across all calls, retries and waits in one request. The end-to-end limit for provider faults is 45 seconds. When the provider cannot answer, the reply is a JSON `Failure` body with a stable code, never a plain `500`:

| Status | Code | Meaning and recovery |
|---|---|---|
| `429` | `PROVIDER_RATE_LIMITED` | The provider is limiting requests. Wait the `Retry-After` seconds (1 to 60, default 30) and repeat. |
| `502` | `PROVIDER_NOT_FOUND` | The provider does not know the project. Repeating does not help; check the project id. |
| `502` | `PROVIDER_ERROR` | The provider refused the request or sent an answer that could not be read. Repeating the same request does not help. |
| `503` | `PROVIDER_UNAVAILABLE` | The provider cannot be reached or reports a server error. Try again later. |
| `504` | `PROVIDER_TIMEOUT` | The provider did not answer within the time limit. Try again later. |

These are not a local `404`, which means the server (or, for CurseForge projects, the CurseForge integration) is not available to you. Nothing is changed by any of these failures, so repeating the request is safe.

Rate limit: 20 requests/min/IP on login, refresh and enroll.

### 3.5 Create players

Create each with `admin/users`, then give them the server URL, `CONTROL_PLANE_UUID`, username and password through a safe channel.

## 4. Host A: agent (read-only mods folder)

Full reference: [docker/agent/README.md](../docker/agent/README.md). Run everything in `docker/agent`.

1. `cp .env.example .env` and set `MODSYNC_STATE_PATH` (writable state dir), `MINECRAFT_SERVERS_PATH` (Crafty servers root, mounted read-only at `/minecraft`), `MODSYNC_SCAN_INTERVAL` (seconds, default 300) and `MODSYNC_SERVER_URL`. The container runs as UID 10001.
2. Build and pin the server:
   ```bash
   docker compose --env-file .env build
   docker compose --env-file .env run --rm agent setup --server-url https://modsync.example.org --trust-server-id CONTROL_PLANE_UUID
   ```
3. Put the admin's enrollment token at `$MODSYNC_STATE_PATH/enrollment-token`, then register and delete it:
   ```bash
   docker compose --env-file .env run --rm agent register --enrollment-token-file /app/state/enrollment-token
   rm "$MODSYNC_STATE_PATH/enrollment-token"
   ```
4. Give the admin the new agent id (`admin/agents`) so they assign it (§3.3).
5. Map the alias to the server's `mods` folder and scan once:
   ```bash
   docker compose --env-file .env run --rm agent map survival /minecraft/SERVER_DIR/mods
   docker compose --env-file .env run --rm agent scan --server SERVER_UUID
   ```
6. Run continuously:
   ```bash
   docker compose --env-file .env up -d
   ```

Without Docker (JVM): `modsync-agent --state-dir DIR setup|register|map|scan|run [--interval 30..86400]|status|doctor`. Use `status` and `doctor` to troubleshoot. The agent only makes outbound HTTPS calls and never talks to players.

## 5. Player: Host C

### 5.0 Install the client (detailed)

Install the client from a published release. The steps use Linux with Bash and GNU tools; on Windows, use the Windows steps in place of Step 3.

**Step 1 — Download from a published release.** In a browser, open [GitHub Releases](https://github.com/athegreat90/minecraft-modsync/releases) and pick the release your administrator recommends, or the newest one. Releases are currently prereleases, so there is no "latest" stable download. These steps support development tags of the form `vX.Y.Z-dev.<timestamp>.<commit>`. From the **same** release, save these into a new, empty folder:

- `modsync-client-<tag>.zip` (not `client-tui`, not "Source code")
- `SHA256SUMS`

**Step 2 — Install Java 25 or newer.** `java -version` must report 25+. On Linux you also need `unzip`.

**Step 3 — Verify, then extract.** Open a terminal in the download folder, run `bash`, and paste the whole block. It extracts only if `SHA256SUMS` has exactly one entry for your ZIP, the checksum matches and the ZIP is not already extracted there.

```bash
if alias modsync >/dev/null 2>&1; then unalias modsync; fi
unset -f modsync
zips=(modsync-client-*.zip)
zip=${zips[0]}
dir=${zip%.zip}
if [[ ${#zips[@]} -eq 1 && -f $zip && ! -e $dir && ! -L $dir &&
      $zip =~ ^modsync-client-v[0-9]+\.[0-9]+\.[0-9]+-dev\.[0-9]{14}\.[0-9a-f]{40}\.zip$ ]] &&
   entry=$(awk -v f="$zip" '$2 == f || $2 == "*" f' SHA256SUMS) &&
   [[ $entry =~ ^[0-9a-f]{64}"  "(.*)$ && ${BASH_REMATCH[1]} == "$zip" ]] &&
   printf '%s\n' "$entry" | sha256sum --check --strict - &&
   unzip -q "$zip"
then
  modsync_client_dir="$PWD/$dir"
  modsync() { "$modsync_client_dir/bin/modsync-client" "$@"; }
  echo "Verified launcher: $modsync_client_dir/bin/modsync-client"
  modsync --help
else
  modsync() { echo 'modsync is disabled: the download was not verified and extracted.' >&2; return 1; }
  echo 'STOP: do not use this download.' >&2
  echo 'Download both files again into a new, empty folder and retry.' >&2
  echo 'If it still fails, tell your administrator.' >&2
  false
fi
```

You should see `OK` for the ZIP, the launcher path, then the command list. Never extract or run a download that fails this check.

- If you see `OK` but no command list, the client did not start. Check `java -version` (Step 2), then run `modsync --help`.
- The block defines `modsync` for this terminal only; later examples use it. In a new terminal, do not paste the block again. Go to the download folder and type `./modsync-client-<tag>/bin/modsync-client` wherever this guide says `modsync`.

**Windows (in place of Step 3):**

1. In PowerShell, in the download folder, run `Get-FileHash -Algorithm SHA256` followed by your ZIP's file name.
2. Open `SHA256SUMS` in a text editor. Continue only if your ZIP's exact file name is listed once, with the same hash (letter case aside). Otherwise, do not use the download; tell your administrator.
3. Extract the ZIP into a new folder; do not overwrite an earlier extraction.
4. Wherever this guide says `modsync`, type the path to `bin\modsync-client.bat` inside the extracted folder. Run the commands in 5.1 one at a time, and continue only if the previous one succeeded.

**Step 4 — Get four values from your administrator:** the server URL (it starts with `https://`), the `CONTROL_PLANE_UUID`, your username and your password.

Get the UUID through a channel you already trust, such as in person. Do not copy it from the server you are about to connect to.

### 5.1 First-time setup

Replace the URL, UUID and username. `login` asks for your password on the console and does not show what you type. The commands stop at the first failure, so no password is requested unless `setup` succeeds.

```bash
modsync setup --server-url https://modsync.example.org --trust-server-id CONTROL_PLANE_UUID &&
  modsync login --username alex &&
  modsync connection test &&
  modsync servers list
```

If the identity or TLS certificate is rejected, stop and ask your administrator. Do not work around the check: keep HTTPS, and never replace your UUID with one the server reports.

State lives in `~/.modsync` (override with `--state-dir`). Always pass `--trust-server-id` with the UUID from Step 4. If the server's UUID changes later, the client refuses to talk to it (identity pinning).

For unattended use, `login` also accepts `--password-file`. Keep that file readable only by you.

Every command and group answers `--help`. Help is never colored.

#### Optional tools, upgrade and uninstall

**Interactive TUI:** it needs Java 25 and the separate `modsync-client-tui` distribution. [Build it from source](#51a-build-from-source-optional), or download its ZIP from the same release and check its `SHA256SUMS` line before extracting. Start it with `modsync interactive --tui-home DIR` (or set `MODSYNC_TUI_HOME`). At the `modsync>` prompt, enter commands without the `modsync` prefix. Built-in commands differ between releases; to leave, you can always close the terminal.

**Upgrade:** repeat Steps 1–3 with the new release in another new, empty folder. Your state in `~/.modsync` is kept. If you scheduled `auto run`, point the schedule at the new launcher.

**Uninstall:** delete the download folder and `~/.modsync` (this also removes your saved login and cached manifests; it does not touch your Minecraft folder).

**Deploy scripts:** install with the steps above. [Section 11](#11-deploy-scripts-one-per-phase) covers separate scripts; do not use `04-client.zsh` on platforms without a native build, because it does not verify the Java ZIP it downloads there.

#### Readable and JSON output (changed in 0.25.0)

Three commands print text for people by default and JSON with `--json`:

| Command | Default output | With `--json` |
|---|---|---|
| `servers list` | Name, full server ID, Minecraft version and loader; published revision and inventory time when the server reports them | The server response exactly as received |
| `mods list --instance NAME` | Each jar with the mod ids and versions it declares | The same output as `mods scan`, which is unchanged |
| `sync apply ... --dry-run` | Each operation and file name, with the reason below | A JSON array of the plan's operations, including artifact details |

```text
$ modsync servers list
Survival
  ID: 3f0c9a52-7a1e-4c1b-9d2e-5b8f6a4c1d20
  Minecraft 1.21.1, neoforge 21.1.77
```

**Migrating scripts:** add `--json` wherever a script reads the output of these three commands. Before 0.25.0 `servers list` printed the server response and `mods list` printed the inventory JSON; the old dry-run lines were not JSON and have no equivalent, so parse the new array instead. The readable layouts may change between releases.

`--json` works on `sync apply` only together with `--dry-run`. Without it the command fails before doing anything.

Limits of the readable layouts:

- Lines stay within 80 columns. A long name, id or version is split across indented lines, so copy such values from the JSON output. Wide characters count as two columns.
- Control and formatting characters in names, ids, versions and reasons are shown as `?`. This includes terminal escape codes and the invisible joiner inside some emoji.
- Hashes, sizes, classifications and artifact details are only in the JSON output.
- Other commands, including `sync plan`, `personal list` and `sync cached`, print as before and are not wrapped or filtered.

### 5.1a Build from source (optional)

Players do not need this. It requires Git and JDK 25, and the first build needs internet access.

```bash
git clone https://github.com/athegreat90/minecraft-modsync.git
cd minecraft-modsync
./gradlew :modsync-client:installDist
```

On Linux, in the same terminal, define `modsync` for the built launcher, then continue with [5.1](#51-first-time-setup):

```bash
modsync_client_dir="$PWD/modsync-client/build/install/modsync-client"
modsync() { "$modsync_client_dir/bin/modsync-client" "$@"; }
```

On Windows, build as in [section 1](#1-prerequisites-and-build), then type `.\modsync-client\build\install\modsync-client\bin\modsync-client.bat` wherever 5.1 says `modsync`, one command at a time. For the TUI, build `:modsync-client-tui:installDist`.

### 5.2 Register your Minecraft instance

```bash
modsync instances discover
# or
modsync instances add survival "/path/to/instance" --minecraft-version 1.21.1 --loader neoforge [--loader-version 21.1.172]
modsync mods scan --instance survival         # full inventory as JSON
modsync mods list --instance survival         # readable; --json matches mods scan
```
PowerShell path example: `"$env:APPDATA\.minecraft"` or your launcher's instance folder.

### 5.3 Sync

**Close Minecraft first.**

```bash
modsync sync plan --instance survival --server SERVER_UUID --out plan.json [--profile PROFILE_UUID] [--include-optional] [--approve-removal FILE ...]
modsync sync apply --instance survival --plan plan.json --dry-run     # preview only; add --json for scripts
modsync sync apply --instance survival --plan plan.json
modsync sync verify --instance survival
```

Plan operations: `INSTALL`, `UPDATE`, `KEEP`, `DISABLE`, `REMOVE_MANAGED`, `QUARANTINE_DUPLICATE`, `SKIP` (unmanaged files are never touched), `CONFLICT`, `MANUAL_ACTION_REQUIRED`.
A plan containing `CONFLICT` or `MANUAL_ACTION_REQUIRED` is blocked; fix it before applying. `apply` re-checks that the published manifest has not changed.

#### Duplicate mod versions

ModSync identifies mods by the mod id declared in their metadata, not by file name, so two jars of the same mod are found even when their file names differ. The plan names the version it keeps and the older file for every duplicate:

| Situation | Plan result | What you do |
|---|---|---|
| Older version installed by ModSync | `REMOVE_MANAGED` (needs a policy that allows removals in automatic mode) | Nothing; `apply` removes it with a backup |
| Older version you installed yourself | `MANUAL_ACTION_REQUIRED` ("removing it needs your approval") | Re-run `sync plan ... --approve-removal FILE`; the file becomes `QUARANTINE_DUPLICATE` and is moved to a recoverable backup under `.modsync/<session>/backup` (`sync rollback` restores it) |
| Installed version is newer than the exact version the server pins | `CONFLICT`; ModSync never downgrades or installs a second copy | Ask the server administrator to publish that version or newer, or remove your file yourself |
| Version order, version or Minecraft/NeoForge compatibility cannot be established (missing version, unknown format, multi-mod jar) | `CONFLICT` | Decide manually which file to keep and remove the other |

Automatic synchronization (`auto run`) never removes files you installed yourself and never reports `UpToDate` while two files provide the same mod. `sync verify` fails and lists duplicates (`DUPLICATE mod <id> is provided by ...`). Manifests published before 0.4.1 carry no mod identity: ModSync still refuses to install a downloaded jar that would duplicate an installed mod id, and the server administrator should publish a new revision to restore full duplicate planning.

### 5.3a Automatic synchronization (opt-in, per instance)

Automatic mode needs explicit consent for each instance and never runs while Minecraft is using it. When the last pass stayed pending or failed, `auto status` also prints a `reason:` line, with the error's class and message when a pass failed, and the path of `auto.log`. Every pass appends one line to `auto.log` in the state directory (`~/.modsync` by default), which is the only trace of a pass started by a scheduler; the file starts over above 256 KiB and never leaves the computer.

```
modsync auto enable --instance main --server <server-uuid> --policy AUTO_APPROVED_INSTALL --yes
modsync auto status
modsync auto run --once          # one pass; use from a scheduler, exits non-zero on failure
modsync auto run                 # foreground loop: 15 min interval, jitter and exponential backoff
modsync auto approve-removal --instance main Old-Mod-1.0.jar   # let automatic passes move this older duplicate to a backup
modsync auto approve-removal --instance main --always          # approve every older duplicate in advance (one-time setup)
modsync auto approve-removal --instance main --clear           # forget the approvals, the standing one included
modsync auto disable --instance main
modsync auto schedule --platform systemd --executable /opt/modsync/bin/modsync   # or --platform windows
```

Policies: `AUTO_APPROVED_INSTALL` (new required mods only), `AUTO_APPROVED_UPDATE` (+ version updates), `AUTO_ALL_MANAGED` (+ removal of mods the server previously required). Conflicts, unknown classifications, unmanaged files and personal-profile mods are never changed automatically; such plans stay pending and are reported as `SYNC_PENDING`. If the game runs, the pass is deferred (`PENDING_GAME_EXIT`). The client checks the published revision first and skips scanning/downloading when it is unchanged and was verified within 24 hours. After each pass it uploads an inventory (file names and hashes, no paths) to `POST /api/v1/client/inventory`.

An older duplicate that you installed yourself is only removed after you approve it by file name with `auto approve-removal`; the pending reason prints the exact command. The approval covers that name only, is removed with `--clear` and is forgotten when you run `auto enable` again. To stop approving each update by hand, give a standing approval once with `auto approve-removal --instance main --always` (or `auto enable ... --auto-remove-older-duplicates`): every unmanaged older duplicate is then moved to a backup automatically. It never touches a duplicate that is newer than the published one or whose newest version cannot be established; those stay pending. The removal moves the file to a recoverable backup (`sync rollback`) and is allowed under every automatic policy. Replacing a file ModSync installed (an update, or the removal of an older managed copy) still needs `AUTO_APPROVED_UPDATE` or `AUTO_ALL_MANAGED`; when the policy is the only blocker the pending reason names the operations and the `auto enable` command that widens it.

A pass that finds nothing to do still checks in: it sends a fresh inventory (the mods folder is rescanned) without planning or installing anything, so the server keeps showing the client as online. The server calls an instance online for 90 minutes after its last report, which covers the 15-minute loop, the 30-minute scheduler task and a pass that backed off after failures; beyond that it shows `Offline`, and after 24 hours `Inventory stale`. The server page shows each client's last seen time with its age. `modsync auto status` prints `last report: <time> OK` or `FAILED: <cause>` for the last attempt to report, and the server log has one line per report (instance, sequence, activity, number of mods; never file names) and a `back online ... was silent for N min` line when a client returns after a long silence.

When a pass stays pending or fails, the client also sends the same reason to its server (at most 300 characters, text only), and the coverage table of the server page shows it under the status. File names in it are visible to everyone who can open that server page; a client that predates 0.20.0 sends nothing.

Game detection looks for a Java process whose command line contains the instance directory; launchers that do not pass it cannot be detected, so close the game before scheduled runs when in doubt.

### 5.4 Roll back and offline use

```bash
modsync sync rollback --instance survival      # latest transaction only
modsync sync cached --server SERVER_UUID       # inspect cached manifest
```
If an installation was interrupted, run `rollback` before applying again.

### 5.5 Personal mods and other helpers

```bash
modsync personal import profile.json   # Modrinth projects the server doesn't provide ("unsupported" server side)
modsync personal list
modsync config show
modsync config set server-url https://new.example.org
modsync doctor
modsync interactive --tui-home DIR   # JLine TUI from modsync-client-tui (or env MODSYNC_TUI_HOME); needs Java 25
```

Importing a profile asks Modrinth within about 40 seconds in all, retries and waits included. When it cannot be stored right now, nothing is saved and running the same import again is safe. The JSON body names the reason. A provider problem is `429` `PROVIDER_RATE_LIMITED` (wait the `Retry-After` seconds, 1 to 60), `502` `PROVIDER_NOT_FOUND` or `PROVIDER_ERROR` (Modrinth does not know a project, refused the request or sent an unreadable answer; repeating does not help until the profile changes), `503` `PROVIDER_UNAVAILABLE` or `504` `PROVIDER_TIMEOUT` (try again later). A busy server is different: `503` `PROFILE_SAVE_BUSY` means other saves kept colliding with this one, so wait the `Retry-After` seconds, normally 1. A profile id that belongs to another user is refused with `409`. So is a profile listing two projects whose ids differ only in letter case (code `PROFILE_PROJECT_ID_COLLISION`): the server stores project ids as one key in that case, so remove one of the two artifacts and import again; nothing was saved. While the server is in maintenance mode every change, imports included, answers a plain `503` without that body or `Retry-After`. The CLI currently prints only the HTTP status of a failed request, not the code.

Profile ids are UUIDs in their full 36-character form (`8-4-4-4-12` hex digits). Upper-case letters are accepted in the request path and stored lower-case, so both spellings are the same profile, but the `id` inside the imported profile must be the lower-case form (otherwise `400`); shortened forms such as `1-1-4000-8000-1` are refused with `400`.

## 6. End-to-end example

| # | Who | Command |
|---|---|---|
| 1 | Admin | §2 deploy, write down `CONTROL_PLANE_UUID` |
| 2 | Admin | §3.1 login; `POST admin/servers` → `SERVER_UUID` |
| 3 | Admin | `POST admin/enrollments --secret-field token` → give token file to operator |
| 4 | Operator | §4 steps 2–3, report `AGENT_UUID` |
| 5 | Admin | `PUT admin/servers/SERVER_UUID/assignment` |
| 6 | Operator | §4 step 5 (`map`, `scan`) |
| 7 | Admin | §3.4 inventory → classify all → preview → publish |
| 8 | Admin | `POST admin/users` for each player |
| 9 | Player | §5.1–5.3 |

## 7. Backup, restore, maintenance

```bash
scripts/backup/export.sh docker/server/compose.yaml backup.sql        # refuses to overwrite; writes backup.sql.sha256
MODSYNC_RESTORE_CONFIRMED=fresh-database scripts/backup/import.sh docker/server/compose.yaml backup.sql
```
These scripts target the bundled `mariadb` service; with an external MariaDB ([2.1](#21-use-an-existing-external-mariadb-instead-of-the-bundled-one)) use [7.1](#71-back-up-and-restore-an-external-mariadb). Restore only into an isolated, fresh database. Set `MODSYNC_MAINTENANCE` in `.env` and recreate the container for maintenance mode. See [HOST_MIGRATION.md](../HOST_MIGRATION.md) and [DATABASE.md](../DATABASE.md).

### 7.1 Back up and restore an external MariaDB

Run this from the directory that holds `secrets/`. The password is read inside a temporary container, so it appears neither on the command line nor in the output. Replace the host and user with yours.

```bash
set -o pipefail
umask 077
docker run --rm --user root --entrypoint sh \
  -v "$PWD/secrets/db_password:/run/secrets/db_password:ro" \
  -v "$PWD/secrets/db_ca:/run/secrets/db_ca:ro" \
  mariadb:11.4.14 -c 'MYSQL_PWD="$(cat /run/secrets/db_password)" exec mariadb-dump -h db.example.org -u modsync \
    --ssl-ca=/run/secrets/db_ca --ssl-verify-server-cert --single-transaction --quick --hex-blob --triggers modsync' \
  | gzip > modsync-backup.sql.gz
gzip -t modsync-backup.sql.gz && zcat modsync-backup.sql.gz | tail -1   # must print "-- Dump completed ..."
```

- Without TLS to the database, drop the `db_ca` mount and the two `--ssl` options.
- Add `--network host` if the database name only resolves on the Docker host.
- The dump holds account data: keep it readable by the operator only.

To restore, create an empty database that the user may write, then pipe the dump into the `mariadb` client of the same image: `zcat modsync-backup.sql.gz | docker run --rm -i ... -c 'MYSQL_PWD="$(cat /run/secrets/db_password)" exec mariadb -h db.example.org -u modsync <empty-database>'`, with the same mounts and TLS options.

### 7.2 Upgrade a deployment

1. Read the [changelog](../CHANGELOG.md) from your version to the target, and [DATABASE.md](../DATABASE.md) for each new migration. Compare your compose files with the target's.
2. Take the image names and digests from the release asset `release-manifest.json` (`images.server`, `images.agent`).
3. Back up the database ([7](#7-backup-restore-maintenance) or [7.1](#71-back-up-and-restore-an-external-mariadb)) and copy each `.env`.
4. Server: change only the image in `.env` (`MODSYNC_SERVER_IMAGE=<image>@<digest>`, or `MODSYNC_VERSION=<tag>` with the [deploy scripts](#11-deploy-scripts-one-per-phase) layout). Run `docker compose up -d --wait` with the same `-f` files the deployment already uses.
5. Check that the container is healthy, that its log reports the expected Flyway schema version and no errors, and that you can sign in.
6. Agent: the same with `MODSYNC_AGENT_IMAGE` (or `MODSYNC_VERSION`). Its log should show a scan.

To roll back, restore the `.env` copy and recreate the container. Migrations stay applied: follow the rollback notes in [DATABASE.md](../DATABASE.md) for each one, or restore the backup into a fresh database.

## 8. Developer commands

```bash
./gradlew check :modsync-server:bootJar :modsync-agent:installDist :modsync-client:installDist :modsync-client-tui:installDist
python3 scripts/check-architecture.py
python3 scripts/openapi.py --check
python3 -m unittest discover -s scripts/release -p 'test_*.py'
python3 -m unittest discover -s scripts/repository -p 'test_*.py'
python3 -m unittest discover -s scripts/backup -p 'test_*.py'
python3 scripts/integration/distributed.py     # 3-host TLS fixture (needs Docker)
```
On Windows use `.\gradlew.bat` and `python` instead of `python3`.

## 9. Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| "Control-plane identity changed/mismatch" | Wrong `--trust-server-id`, or the DB was recreated | Verify `GET /api/v1/info`; re-run `setup` only if you trust the change |
| HTTP 426 | Client/agent protocol or version header unsupported | Update to a matching release |
| HTTP 429 | Over 20 requests/min on login/refresh/enroll | Wait a minute |
| Enrollment fails | Token expired (60–3600 s TTL) or already used | Create a new one |
| `servers list` is empty/no revision | Nothing published yet | §3.4 |
| Plan is blocked | `CONFLICT` or `MANUAL_ACTION_REQUIRED` | Read the plan, resolve the file or dependency, re-plan |
| Plan says "removing it needs your approval" | An older duplicate that ModSync did not install | Re-plan with `--approve-removal FILE`, or remove the file yourself |
| "Published manifest changed" | A newer revision was published after `plan` | Run `sync plan` again |
| Publish rejected, "preview again" | Policy or snapshot changed | Re-run preview |
| Interrupted installation | Crash or game running during apply | `sync rollback`, then retry with Minecraft closed |
| Inventory stale | Agent stopped or token revoked | `agent status`/`doctor`, check container, re-enroll |
| `auto status` shows `lastOutcome=FAILED` (the `reason:` line names the error; `auto.log` has the history); `sync verify` throws `IllegalArgumentException` | The published manifest pins older versions of mods you already have in a newer, unmanaged version, so the installer refuses ("Installation would leave several files for the same mod") and nothing was ever applied | Run `sync plan` and compare the INSTALL lines with your mods folder. Fix it at the source: update the Minecraft server's mods to the versions you run, approve the new hashes and publish a new revision (§3.4); or move your newer copies away |
| Dashboard: Classify seems to do nothing | Before 0.5.2 the form opened at the top of the section, far from a long mod list | Update the server to 0.5.2 or later |
| Dashboard: after signing in nothing happens until you type `https://<host>/ui` | The server sits behind a TLS proxy without `MODSYNC_FORWARD_HEADERS=framework`, so redirects point to `http://` and the `Secure` session cookie is not sent | Set `MODSYNC_FORWARD_HEADERS=framework` on Host B and recreate the container ([SSO guide](security/SSO_SETUP.md#12-troubleshooting)) |
| The site answers `502 Bad Gateway` right after the server container was recreated | The port is bound to `127.0.0.1` again, usually because `.env` holds a second `MODSYNC_BIND_ADDRESS` line (Compose uses the last one), so a proxy on another machine cannot reach it | `docker compose config \| grep host_ip` and `grep MODSYNC_BIND_ADDRESS .env`; the server log shows only health checks | Keep one `MODSYNC_BIND_ADDRESS` line with the address the proxy reaches, then `docker compose up -d --no-deps --force-recreate <server>` with the same `-f` files |
| Dashboard sign-in ends on "This account is not an administrator" | The account has the CLIENT role; only ADMIN accounts can use the dashboard | Sign in with an administrator account (the Users page lists every role) |
| Dashboard sign-in ends on "The page was out of date" | The login form was loaded before the CSRF token changed, usually because the login page was open in a second tab | Sign in again from the fresh page and keep one tab on the login page |
| Windows: replacing `modsync.exe` or the TUI folder fails with "Permission denied" / "Device or resource busy" | The program or its JVM is still running (the TUI runs as a separate `java.exe` from `tui\lib`) | Rename a running `modsync.exe` first (Windows allows it), then copy the new file; end the TUI's `java.exe` before swapping its folder. Check downloads against `SHA256SUMS` of the release |
| Agent can't read mods | UID 10001 lacks access or wrong mount | Fix permissions; mount `MINECRAFT_SERVERS_PATH` |
| A scan or plan fails naming a JAR, ending in `[JAR_…]` | One file in the mods folder could not be accepted; nothing is scanned or planned | Find the code below, fix that file and run again |

**JAR error codes.** The message names the file (basename only), says how to recover and ends with a stable code in brackets. Scripts should match the code, not the wording: take the last `[JAR_…]` of the error line, for example with the regular expression `\[(JAR_[A-Z_]+)\]$`. The code is part of the error log line; standard output, JSON documents and exit codes are unchanged.

| Code | Meaning | Fix |
|---|---|---|
| `JAR_EMPTY` | The file has zero bytes | Download it again |
| `JAR_TRUNCATED` | The file starts like a JAR but is cut off | Download it again, or wait for the copy to finish |
| `JAR_UNREADABLE` | The archive is damaged, or the file could not be read | Check the file and the disk; replace it |
| `JAR_PERMISSION_DENIED` | The user running ModSync may not read it | Fix the file permissions |
| `JAR_METADATA_INVALID` | Its TOML or Fabric JSON metadata is malformed | Replace it with a fixed build |
| `JAR_UNSAFE_NAME` | The name is unsafe, or the file is a symbolic link | Rename it, or replace the link with a regular file |
| `JAR_TOO_LARGE` | It exceeds the size limit (512 MiB) | Use a smaller build or move it out of the folder |
| `JAR_CHANGED_DURING_SCAN` | It was modified while being scanned | Stop whatever writes to the folder, then retry |
| `JAR_TOO_MANY_ENTRIES` | The archive has more than 100,000 entries | Replace it or re-download it, or move it out of the folder |
| `JAR_METADATA_TOO_LARGE` | A metadata entry the scanner reads, including the manifest when it is needed, exceeds 1 MiB | Replace it or re-download it, or move it out of the folder |

These codes concern a single JAR. Limits on the folder as a whole (more than 10,000 JARs, more than 2 MiB of metadata in total) and a change to the list of JARs during the scan have no `JAR_` code.

## 10. Cheat sheet

| Variable | Used by | Meaning |
|---|---|---|
| `MODSYNC_SECRETS_DIR` | server compose | Absolute path to secrets |
| `MODSYNC_BIND_ADDRESS` | server compose | Listen address (default `127.0.0.1`, for a proxy on the same host). With the proxy on another machine, set the one LAN or Tailscale IP it reaches, never `0.0.0.0`. Define it once in `.env`: Compose uses the last duplicate line |
| `MODSYNC_MAINTENANCE` | server compose | Maintenance mode |
| `MODSYNC_SERVER_IMAGE` | server compose | Image override |
| `MODSYNC_STATE_PATH` / `MODSYNC_STATE_DIR` | agent | State directory |
| `MINECRAFT_SERVERS_PATH` | agent compose | Read-only mount of Crafty servers |
| `MODSYNC_SERVER_URL` | agent | API URL |
| `MODSYNC_SCAN_INTERVAL` | agent | Seconds between scans (default 300) |

Token lifetimes: access 1 h, refresh 30 d, agent credential 30 d.

## 11. Deploy scripts (one per phase)

`scripts/deploy/` automates each phase with the same options in **zsh** (`.zsh`) and **PowerShell** (`.ps1`); see [scripts/deploy/README.md](../scripts/deploy/README.md) for per-phase options and ready-made prompts for Claude Code, Codex and Antigravity. Each script is fail-fast, prints no secrets, supports `--help` (`Get-Help .\script.ps1` in PowerShell), and runs on the host where that phase belongs.

| Phase | Host | zsh | PowerShell | What it does |
|---|---|---|---|---|
| 1 | B | `01-server.zsh` | `01-server.ps1` | Generate secrets, write `modsync-deploy/server/.env`, pull the GHCR image, `docker compose up -d`, wait for health, print `/api/v1/info` |
| 2 | Admin machine | `02-admin.zsh` | `02-admin.ps1` | Download the client + `admin.py` from the GitHub Release, pin the server, log in as `admin`, register a Minecraft server, write an enrollment token file |
| 3 | A | `03-agent.zsh` | `03-agent.ps1` | Write `modsync-deploy/agent/.env`, pull the GHCR image, pin, register (token deleted afterwards), map, optional first scan, start |
| 4 | C (player) | `04-client.zsh` | `04-client.ps1` | Download the native client from the Release (checksum-verified), optional PATH entry, pin, login, connection test, add or discover an instance |

### 11.1 Run without the repository (GHCR images and Release downloads)

The scripts never build anything. They use the images published to GHCR (`ghcr.io/athegreat90/minecraft-modsync-server` and `-agent`) and the native client from the GitHub Release, so you only need the script you want to run (plus Docker for phases 1 and 3, and Python 3 for phase 2):

```bash
curl -fsSLO https://raw.githubusercontent.com/athegreat90/minecraft-modsync/main/scripts/deploy/01-server.zsh
chmod +x 01-server.zsh && ./01-server.zsh --url http://127.0.0.1:8080
```
```powershell
Invoke-WebRequest https://raw.githubusercontent.com/athegreat90/minecraft-modsync/main/scripts/deploy/01-server.ps1 -OutFile 01-server.ps1
.\01-server.ps1 -Url http://127.0.0.1:8080
```

Shared options on every phase:

| zsh | PowerShell | Meaning |
|---|---|---|
| `--version TAG` | `-Version TAG` | Release tag for the images and client. Default: the newest GitHub release (pre-releases included if there is no stable one) |
| `--repo OWNER/REPO` | `-Repo OWNER/REPO` | Publisher of the images/release (default `athegreat90/minecraft-modsync`; use it for a fork) |
| `--work-dir DIR` | `-WorkDir DIR` | Where compose files, `.env`, secrets and the downloaded client live (default `./modsync-deploy`) |

What gets created under the work dir: `server/compose.yml` (+ `compose.external-db.yml`), `server/.env`, `secrets/` (phase 1), `agent/compose.yml` and `agent/.env` (phase 3), `bin/modsync` (phases 2 and 4). A compose file next to the script (`scripts/deploy/server/compose.yml`, `agent/compose.yml`) is used when present; otherwise it is downloaded from the release tag, falling back to `main` if the tag predates it. Phases 2 and 4 download `modsync-<platform>` and verify it against the release's `SHA256SUMS`; native builds exist for linux-x64, linux-arm64 and windows-x64 (other platforms use the Java client zip and need Java 25+). If the GHCR packages are private, run `docker login ghcr.io` first.

The phase 2 password file is now `modsync-deploy/secrets/bootstrap_password` (adjust the examples below if you used another `--work-dir` or `--secrets-dir`).

```zsh
# Phase 1, on Host B
scripts/deploy/01-server.zsh --url http://127.0.0.1:8080

# Phase 2, admin machine (needs the controlPlaneId printed by phase 1)
scripts/deploy/02-admin.zsh --server-url https://modsync.example.org --control-plane-id CONTROL_PLANE_UUID \
  --password-file modsync-deploy/secrets/bootstrap_password --name survival --minecraft-version 1.21.1

# Phase 3, on Host A (token file from phase 2)
scripts/deploy/03-agent.zsh --server-url https://modsync.example.org --control-plane-id CONTROL_PLANE_UUID \
  --token-file ./enrollment-token --state-path /srv/modsync/agent --servers-path /srv/crafty/servers \
  --alias survival --mods-dir survival/mods

# Phase 4, on the player's machine
scripts/deploy/04-client.zsh --server-url https://modsync.example.org --control-plane-id CONTROL_PLANE_UUID \
  --username alex --password-file ~/alex.pw --instance-name survival --instance-path ~/mc/survival \
  --minecraft-version 1.21.1 --loader neoforge --add-to-path
```

```powershell
.\scripts\deploy\01-server.ps1 -Url http://127.0.0.1:8080
.\scripts\deploy\02-admin.ps1 -ServerUrl https://modsync.example.org -ControlPlaneId CONTROL_PLANE_UUID `
  -PasswordFile .\modsync-deploy\secrets\bootstrap_password -Name survival -MinecraftVersion 1.21.1
.\scripts\deploy\03-agent.ps1 -ServerUrl https://modsync.example.org -ControlPlaneId CONTROL_PLANE_UUID `
  -TokenFile .\enrollment-token -StatePath D:\modsync\agent -ServersPath D:\crafty\servers -Alias survival -ModsDir survival/mods
.\scripts\deploy\04-client.ps1 -ServerUrl https://modsync.example.org -ControlPlaneId CONTROL_PLANE_UUID `
  -Username alex -PasswordFile $HOME\alex.pw -InstanceName survival -InstancePath "$env:APPDATA\.minecraft" `
  -MinecraftVersion 1.21.1 -Loader neoforge -AddToPath
```
If PowerShell blocks scripts: `Set-ExecutionPolicy -Scope Process Bypass`.

Notes:

- Between phases 3 and 4 the administrator still has to **assign the agent, classify, preview and publish** ([section 3](#3-administrator-log-in-and-drive-the-api)); those steps depend on human decisions, so they are not scripted. Phase 2 prints `SERVER_UUID`; the agent id comes from `GET admin/agents`.
- Phase 1 supports an existing MariaDB via `--db-host` / `-DbHost` (also `--db-port`, `--db-name`, `--db-user`, `--db-password-file`, `--db-ssl-mode`, `--db-url`, `--skip-db-check`); see [2.1](#21-use-an-existing-external-mariadb-instead-of-the-bundled-one).
- Phase 1 does not set up TLS; put a reverse proxy in front before phases 2-4, which require HTTPS.
- On Linux the server container reads secrets as UID 10001: run phase 1 as root or `chown -R 10001:10001` the secrets directory. On Windows/Docker Desktop, check file sharing if the container cannot read them.
- `MODSYNC_CLIENT` overrides the client launcher used by phase 2.
- The scripts were syntax-checked (zsh `-n`, PowerShell parser) and their `--help`/argument validation exercised, but a live end-to-end deployment has not been run.

## Mod updates

Open a server in the dashboard and choose **Mod updates**.

1. **Check for updates.** Results are stored and marked stale when the server's inventory changes. *Check again without cache* asks the providers again.
2. **Select** stable updates (all at once or one by one). Pre-releases have to be ticked individually.
3. **Preview.** Shows what is replaced and what is added (required dependencies), or why the selection cannot be installed. Nothing changes.
4. **Approve and apply.** Needs *Enable updates* on that page and an agent configured to write ([docker/agent/README.md](../docker/agent/README.md#applying-mod-updates-optional)). The job waits until Minecraft is stopped; stop it yourself and start it again when the job says *Completed*.
5. **Roll back** restores the mod files of the latest completed update. It does not restore the world, so back up the world before updating.

| Job state | Meaning | What you can do |
|---|---|---|
| Queued, Waiting for server stop, Preparing | No file has changed | Cancel |
| Applying, Reconciling | Files are changing or the new inventory is uploading | Wait; do not start Minecraft |
| Completed | Installed; the *Publication* line says whether clients got it | Roll back |
| Rolled back | The originals are in place | Preview again |
| Manual intervention required | The agent could not finish or undo safely | Check the `mods` folder, then *Close job* |

Whether clients receive an update follows the server's publication policy, as for any inventory change.

## Administration dashboard

Host B serves the Angular administration interface at `https://<host-b>/ui` (sign in at `/ui/login` with an `ADMIN` account such as the bootstrap admin, or with Google/GitHub after linking the provider on the Account page; see [SSO setup](security/SSO_SETUP.md)). It works on phones as well as desktops. It shows servers, inventory freshness, scanned mods and their approval state (including `Modrinth verified` or `CurseForge verified` for exact files a publication already verified, `Unknown provider` for the others, `Auto-resolved` for approvals automatic publication recorded, and `Temporary failure` when the last attempt could not reach a mod provider and nothing was published since), the latest manifest, the client coverage matrix and publication history. Administrators can change a server's publication policy, approve a mod's classification with a reason, and request re-evaluation of automatic publication. With an automatic publication policy (any policy but **Manual**), a publication that failed only because a mod provider was unavailable is retried automatically (after 5 minutes, doubling up to once an hour), unless a manifest has been published since the failed attempt began. They can also preview a manifest and [publish it by hand](#publish-a-manifest-by-hand). The interface runs no commands.

### The server page

- The top of the page shows the server's status, **Mod updates**, **Re-evaluate now**, **Preview manifest** and, when the last attempt could not reach a mod provider, **Temporary failure**. **Jump to mods** and **Jump to publication history** move there without reloading the page.
- **Server mods** comes first. The publication policy, publication history, client coverage and latest manifest follow it.
- Narrow the mods table by file name, **Needs review**, **Provider** and **Status**, and order all its pages with **Sort by** (name, status or provider; otherwise the inventory order) and **Direction**. **Reset view** clears them. The choices and the page number are kept in the address, so reload, back, forward and shared links show the same view. Browsing the table publishes nothing.
- **Classify** opens its form directly below the file's row. When the new classification moves the file to another page of a status sort, the page follows it.
- **Publication history** is closed until you open it. It lists five attempts at a time, newest first; **Older** and **Newer** change the page. Choose an attempt to read its complete detail (for example every file that needs review), revision, policy, actor and scan, and **Close details** to return to the list. Reloading the page's data, for example after **Re-evaluate now** or an approval, closes the history again and starts at the newest attempt.

### Publish a manifest by hand

Use this for a server with the **Manual** policy, or for a file no mod provider knows. It works with every policy.

1. **Classify** every scanned file.
2. Choose **Preview manifest**. The preview shows the target server, the current revision, the scan, every scanned file with its full SHA-512, classification and source (`Modrinth`, `CurseForge`, or `Manual` when no provider knows it), and whether the file is added, changed, unchanged or removed. Nothing is published yet.
3. Check the list, then choose **Publish revision N**, or **Cancel** to leave everything as it is.

The published revision is immutable, like any other, and appears in the publication history with your account.

- **Blocked.** The preview names each file that is not approved, could not be looked up or could not be verified, and says when the manifest as a whole is invalid. A provider outage never turns a file into a manual one: preview again later.
- **Nothing changed.** When the latest manifest already says the same, there is nothing to confirm.
- **The server changed since the preview.** A new inventory, approval, policy or manifest invalidates a preview. Nothing was published; preview again.
- **The answer was lost.** The page reads the server's state and tells you what it found. It reports success only when the publication history names the preview you confirmed; otherwise it says that nothing was published or that the outcome is unknown. It never sends the publication again by itself. Reload the page and check the revision and the publication history before you preview again.
- **Files that are not on the server.** A manifest published through the API can list extra files. The preview shows them as removed; use the [API](#34-publish-workflow-after-the-agent-has-scanned) to keep them.

### Your own mods

Mods you wrote yourself are usually unknown to Modrinth and keep automatic publication in review. On a server page choose **Mark as mine** on a file (or tick several files, then **Mark selected as mine** and confirm). Choose whether it applies to this server or to every server with the same loader, and optionally its classification. A registered mod is matched by loader and mod ids, so a rebuilt jar keeps matching; it is never looked up externally.

- Under **Trusted auto** the registration's classification publishes it. Without a classification the file shows "User-Created: classification required".
- Under **Review unknown** each exact file still needs approval: use **Classify** on the server page.
- "User-Created: compatibility conflict" means the jar declares a Minecraft range that does not include the server's version.
- **Classify** alone does not publish a file no provider knows, even as `Server only`: automatic publication also has to identify it. Register it as above, or [publish a manifest by hand](#publish-a-manifest-by-hand) once; automatic publication then carries that exact file over. The **Classify** form reminds you of this. Prefer the manual publication for a jar you did not write, because a registration trusts any file with the same mod ids.
- **My mods** lists every registration: search, sort, edit, disable, enable or remove. Editing approves no file.

Clients are not sent your jar: a client-required mod of your own still has to be installed there by hand. Any jar claiming the same mod ids on a covered server inherits the registration.

### Hints for unknown mods

In the **Classify** form of a file that is neither verified by a provider nor user-created, **Find project** first asks Modrinth whether it knows this exact file. If it does, the project is shown as **Exact file on Modrinth**: classify and approve the file and the next publication can publish it (it stays in review only because Modrinth gives no classification). Otherwise it lists up to five projects found by the mod ids (or, when they find nothing or there are none, the file name) for the server's loader and Minecraft version. With [CurseForge](#curseforge-optional) enabled, up to five CurseForge projects found by the first mod id and the file name are listed too, each marked with its provider. If some of those searches fail, the results of the others are shown. They are hints: nothing is approved or published.

**Ask Claude** appears when the advisor is configured and the file is not an exact match. It compares those projects with the file and picks one or none; asking searches again, so a pick missing from the shown list is named with its own link. It is billed to your Anthropic API key and sends the file name, mod ids and jar metadata to Anthropic. To enable it:

1. Create an API key in the [Claude Console](https://platform.claude.com/) (a separate account from claude.ai) and set a spend limit there.
2. Save it as `anthropic_api_key` in the secrets directory, readable like the other secret files.
3. In `docker/server`: `docker compose -f compose.yaml -f compose.ai.yaml up -d` (keep any other override, such as `compose.sso.yaml`, in the same command).

| Variable | Default | Meaning |
|---|---|---|
| `MODSYNC_AI_MODEL` | `claude-haiku-5-5` | Claude model id; use a current model, for example `claude-opus-5-5` for a more capable and much costlier one, which also gets Anthropic's refusal fallbacks |
| `MODSYNC_AI_DAILY_LIMIT` | `50` | Requests per UTC day; reset by a restart |

One answer per file and candidate set is remembered until the server restarts, and simultaneous clicks share one request. A refused, cut-off or unreadable reply is still billed and is not remembered; the server log says why (`Claude gave no usable answer: ...`). To turn the advisor off, recreate the container without `compose.ai.yaml`. Without Docker, set `MODSYNC_ANTHROPIC_API_KEY` for the server process.

### CurseForge (optional)

CurseForge is off by default. When it is on, a file Modrinth does not know is looked up on CurseForge by its fingerprint, and accepted only when size and SHA-1 also match.

**Read the [CurseForge API terms](https://support.curseforge.com/en/support/solutions/articles/9000207405) first.** They restrict saving and caching API data and products that compete with CurseForge, while ModSync stores the ids of verified files and caches answers for up to an hour. Ask CurseForge for permission before you enable it.

1. Get an API key from the [CurseForge for Studios console](https://console.curseforge.com/).
2. Save it as `curseforge_api_key` in the secrets directory, readable like the other secret files.
3. In `docker/server`: `docker compose -f compose.yaml -f compose.curseforge.yaml up -d` (keep any other override, such as `compose.sso.yaml` or `compose.ai.yaml`, in the same command).
4. Upgrade the scanner agent, which sends the hashes CurseForge needs.

Without Docker, set `CURSEFORGE_ENABLED=true` and `CURSEFORGE_API_KEY` for the server process.

What changes:

- The server page shows **CurseForge verified** and **Manual download required**. ModSync never downloads from CurseForge: each player gets the file from the linked official page and puts it in the instance's `mods` folder. A required CurseForge mod blocks that player's sync until the exact file is there.
- CurseForge says nothing about client or server support, so such a file still needs a classification: yours, one the project already has, or what your players already installed.
- A file published by several CurseForge projects needs manual review.
- While Modrinth is unavailable, CurseForge is not asked, so a file is never settled as manual only because Modrinth was down.
- The page says when CurseForge rejects the key or cannot be reached; Modrinth keeps working.
- Personal profiles accept Modrinth projects only.

To turn it off, recreate the container without `compose.curseforge.yaml`. Published manifests stay valid.

### Managing users

Open **Users** in the dashboard navigation (`/ui/users`): the sidebar on wide screens, or **Menu** on narrower ones. On phones narrower than 576 px, **Menu** also holds your user name and the theme switch.

- **Find accounts:** search by username fragment and filter by role or status. The list shows 25 accounts per page.
- **Create a user:** choose **Create user**, enter a username (letters, digits, `_`, `.`, `-`, up to 100 characters) and a password of 16 to 256 characters twice. New accounts always get the `CLIENT` role. Pass the password to the player through a secure channel.
- **Disable or enable:** a disabled account cannot sign in, refresh or use any token, and its sessions end at once. Its devices stay registered, so enabling it again lets its clients sign in with the same device.
- **Reset a password:** enter the new password twice. Existing sessions and tokens of the account end, so its clients sign in again.
- **Revoke sessions:** ends tokens and sessions only; devices stay valid.
- **Revoke devices:** permanent. A revoked device id can never sign in again, so each client must register with a new one. Tick the confirmation box to proceed.
- **Administrator accounts** are listed but read-only here, and the page rejects changes to them. During maintenance mode the pages stay readable and every change is refused with an error.
- Session cookies are marked `Secure`. For a test deployment without HTTPS set `MODSYNC_SESSION_COOKIE_SECURE=false`, otherwise browsers will not send the cookie and sign-in appears to fail.

