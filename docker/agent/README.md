# Host A

Deploy beside existing Crafty storage. Do not modify the Crafty installation or expose an agent port. Copy `.env.example` to `.env`, set actual host storage/state paths and grant UID 10001 read-only access to intended Minecraft data plus read/write access to its own state.

The administrator on B creates a short-lived enrollment and transfers the token securely into the agent state directory as an enrollment-only file. Do not place the token in shell history or Compose environment examples. Verify B's control-plane UUID independently.

```sh
docker compose --env-file .env build
docker compose --env-file .env run --rm agent setup --server-url https://modsync.example.net --trust-server-id CONTROL_PLANE_UUID
docker compose --env-file .env run --rm agent register --enrollment-token-file /app/state/enrollment-token
docker compose --env-file .env run --rm agent map survival /minecraft/SERVER_DIRECTORY/mods
```

Delete the enrollment-only file securely after acknowledgement. The administrator creates/assigns the logical server to this agent's UUID and alias `survival`. Then:

```sh
docker compose --env-file .env run --rm agent scan --server SERVER_UUID
docker compose --env-file .env up -d
```

The resident agent polls at a configurable interval, adds bounded jitter and stops after eight consecutive failed cycles so an operator/restart policy can handle prolonged failure. Progress, pending snapshots and revocable credentials live in the protected state mount. Credentials rotate before expiry during successful cycles. An agent offline beyond its credential lifetime needs controlled re-enrollment with a new agent assignment.

## Applying mod updates (optional)

The agent is read-only unless you opt a server in. An approved update is then downloaded and verified, the replaced files are backed up in the agent state directory (last three updates per server), and the files are swapped only while Minecraft is stopped. The agent never stops or starts the server.

1. Give the group of the Minecraft files write access to that server's `mods` directory and read access to its world directory. New files must stay readable by the user running Minecraft; a setgid bit on `mods` (`chmod g+rwxs`) keeps the group.
2. In `.env`, set `MINECRAFT_GID` (that group's id) and `MODSYNC_UPDATE_SERVER` (the server directory under `MINECRAFT_SERVERS_PATH`).
3. Recreate the agent with the override, then allow updates for the mapping, naming the world directory:

```sh
docker compose --env-file .env -f compose.yaml -f compose.updates.yaml run --rm agent map survival /minecraft/SERVER_DIRECTORY/mods --allow-updates --world /minecraft/SERVER_DIRECTORY/world
docker compose --env-file .env -f compose.yaml -f compose.updates.yaml up -d
```

4. In the web interface, open the server, go to **Mod updates** and enable updates.

While Minecraft runs, an approved job waits. The agent detects this through the lock the server holds on `world/session.lock`, and holds a shared lock on it from the first download until the new inventory is uploaded, so a server started during an update exits with "already locked" and can be started again afterwards. Do not start the server while a job is in progress: Minecraft loads its mods before it takes the world lock, so a server that is just starting is not yet detected. If the lock file is missing, unreadable or on a network file system, nothing is changed. Rolling back restores mod files only, not the world: back up the world before updating.

To switch it off, run `map survival /minecraft/SERVER_DIRECTORY/mods` without the flags and start the agent without the override.

## Standalone

Standalone: extract the agent JVM distribution, use its `bin/modsync-agent` launcher and the same commands with `--state-dir /protected/path` before the subcommand. A verified native executable is optional. One-shot `scan` needs no resident process or Docker.

`MODSYNC_SERVER_URL` supplies setup's endpoint default; setup records the endpoint/control-plane identity in persistent state. Changing this environment variable alone does not replace enrolled state: rerun setup with the verified UUID. If progress state is lost while credentials remain, explicitly reassign the logical server to increment generation before resuming; never guess a higher sequence.
