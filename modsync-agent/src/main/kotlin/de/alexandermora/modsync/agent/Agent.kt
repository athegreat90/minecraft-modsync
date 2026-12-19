package de.alexandermora.modsync.agent

import de.alexandermora.modsync.domain.*
import de.alexandermora.modsync.protocol.*
import de.alexandermora.modsync.scanner.*
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import picocli.CommandLine
import picocli.CommandLine.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.random.Random
import kotlin.system.exitProcess

private const val UPDATE_POLL_MS = 30_000L

private val logger =
    run {
        System.setProperty("kotlin-logging.logStartupMessage", "false") // keep CLI stderr free of the library banner
        KotlinLogging.logger {}
    }

/**
 * Persistent agent configuration stored in the state directory with owner-only permissions.
 *
 * @property endpoint Base HTTPS URL of the server, without a trailing slash.
 * @property controlPlaneId Control-plane UUID that was explicitly trusted during setup.
 * @property agentId Stable agent UUID presented at enrollment.
 * @property credentials Issued agent credentials, or null before enrollment.
 * @property mappings Local `mods` directory real paths keyed by server-assigned alias.
 * @property worlds World directory real paths of the aliases whose mods this agent may change; empty keeps it read-only.
 */
@Serializable data class AgentConfig(
    val endpoint: String,
    val controlPlaneId: String,
    val agentId: String,
    val credentials: Credentials? = null,
    val mappings: Map<String, String> = emptyMap(),
    val worlds: Map<String, String> = emptyMap()
)

/**
 * Snapshot persisted before delivery so a failed upload is retried with the identical inventory.
 *
 * @property begin Snapshot header sent when opening the upload.
 * @property entries Scanned mod entries delivered one per batch.
 */
@Serializable data class PendingInventory(val begin: SnapshotBegin, val entries: List<ModEntry>)

/**
 * Last server-acknowledged snapshot of one assignment, used to skip unchanged inventories.
 *
 * @property generation Assignment generation the snapshot belongs to.
 * @property sequence Acknowledged snapshot sequence number.
 * @property digest Inventory digest the server acknowledged.
 * @property acknowledgedAt ISO-8601 time the server committed the snapshot.
 * @property curseForgeHashes Whether that snapshot carried CurseForge hashes; false after an upgrade, which forces one
 *   new upload because the digest does not cover them.
 */
@Serializable data class AgentProgress(val generation: Long, val sequence: Long, val digest: String, val acknowledgedAt: String, val curseForgeHashes: Boolean = false)

/**
 * Picocli root command of the outbound-only agent; its subcommands are the annotated member functions.
 *
 * The agent never executes or extracts JARs, refuses symlinks and only makes outbound HTTPS calls. It only reads the
 * local `mods` directories, except those explicitly mapped with `--allow-updates`.
 */
@Command(name = "modsync-agent", mixinStandardHelpOptions = true, description = ["Outbound-only Minecraft inventory scanner"])
class Agent : Runnable {
    /** Directory holding configuration, pending snapshots, progress files and the scan lock. */
    @Option(names = ["--state-dir"], defaultValue = $$"${env:MODSYNC_STATE_DIR:-.modsync-agent}")
    lateinit var stateDir: Path

    /** Location of the agent configuration file inside [stateDir]. */
    private val configFile get() = stateDir.resolve("config.json")

    /**
     * Reads the persisted agent configuration.
     *
     * @return The decoded [AgentConfig].
     */
    private fun config() = wire.decodeFromString<AgentConfig>(Files.readString(configFile))

    /**
     * Writes the agent configuration atomically with owner-only permissions.
     *
     * @param config Configuration to persist.
     */
    private fun save(config: AgentConfig) = secureWrite(configFile, wire.encodeToString(config))

    /**
     * Builds an authenticated API client after re-verifying the pinned control-plane identity.
     *
     * @param config Agent configuration that must contain credentials.
     * @return Authenticated [Api] client.
     */
    private fun api(config: AgentConfig): Api {
        val api = Api(config.endpoint, config.credentials?.token ?: error("Agent is not registered"), "agent")
        require(Api(config.endpoint, component = "agent").capabilities().controlPlaneId == config.controlPlaneId) { "Control-plane identity changed; verify before setup" }
        return api
    }

    /** Prints the usage help when no subcommand is given. */
    override fun run() {
        CommandLine(this).usage(System.out)
    }

    /**
     * Configures the endpoint after the server identity was explicitly trusted.
     *
     * An existing agent identity and mappings are kept; credentials and the permission to update mods are kept only when
     * the control-plane identity is unchanged.
     *
     * @param endpoint Base HTTPS URL of the server.
     * @param trust Control-plane UUID verified out of band.
     */
    @Command(name = "setup")
    fun setup(
        @Option(names = ["--server-url"], required = true, defaultValue = $$"${env:MODSYNC_SERVER_URL}") endpoint: String,
        @Option(names = ["--trust-server-id"], required = true) trust: String
    ) {
        val capabilities = Api(endpoint, component = "agent").capabilities()
        require(capabilities.controlPlaneId == uuid(trust)) { "Server identity does not match explicit trust" }
        val old = if (Files.exists(configFile)) config() else null
        // Credentials and the permission to change files were given to one control plane; another one must get them again.
        val same = old?.takeIf { it.controlPlaneId == capabilities.controlPlaneId }
        val agentId = old?.agentId ?: UUID.randomUUID().toString()
        save(AgentConfig(endpoint.trimEnd('/'), capabilities.controlPlaneId, agentId, same?.credentials, old?.mappings.orEmpty(), same?.worlds.orEmpty()))
        println("Endpoint configured; identity preserved")
    }

    /**
     * Enrolls this agent once with a single-use enrollment token and stores the issued credentials.
     *
     * Refuses to run when credentials exist (use rotation for renewal) or the control-plane identity changed.
     *
     * @param tokenFile File containing the enrollment token; it is never passed on the command line.
     */
    @Command(name = "register")
    fun register(
        @Option(names = ["--enrollment-token-file"], required = true) tokenFile: Path
    ) {
        val c = config()
        require(c.credentials == null) { "Already enrolled; use credential rotation for routine renewal" }
        require(Api(c.endpoint, component = "agent").capabilities().controlPlaneId == c.controlPlaneId)
        val response = Api(c.endpoint).request("/api/v1/enroll", "POST", wire.encodeToString(Enrollment(Files.readString(tokenFile).trim(), c.agentId)))
        save(c.copy(credentials = wire.decodeFromString(response)))
        println("Agent enrolled: ${c.agentId}")
    }

    /**
     * Maps a server-assigned alias to a local `mods` directory.
     *
     * Symbolic links are refused; the real path is stored so later scans cannot be redirected.
     *
     * @param alias Mapping name matching `[A-Za-z0-9_-]{1,100}`.
     * @param mods Existing local mods directory.
     * @param allowUpdates Let approved update jobs change this directory; needs [world]. Omitting it makes the mapping read-only.
     * @param world World directory of that server, used to make sure it is stopped before any file changes.
     */
    @Command(name = "map")
    fun map(
        @Parameters(index = "0") alias: String,
        @Parameters(index = "1") mods: Path,
        @Option(names = ["--allow-updates"]) allowUpdates: Boolean = false,
        @Option(names = ["--world"]) world: Path? = null
    ) {
        require(alias.matches(Regex("[A-Za-z0-9_-]{1,100}")))
        require(Files.isDirectory(mods) && !Files.isSymbolicLink(mods))
        require(allowUpdates == (world != null)) { "--allow-updates and --world go together" }
        require(world == null || (Files.isDirectory(world) && !Files.isSymbolicLink(world)))
        val c = config()
        val worlds = if (world == null) c.worlds - alias else c.worlds + (alias to world.toRealPath().toString())
        save(c.copy(mappings = c.mappings + (alias to mods.toRealPath().toString()), worlds = worlds))
        println(if (world == null) "Local mapping configured (read-only)" else "Local mapping configured; updates allowed")
    }

    /** Applies the pending update job of this agent, if there is one, then returns. */
    @Command(name = "update")
    fun update() {
        exclusively { updateUnlocked() }
    }

    /** Claims and runs an update job; does nothing, not even a request, while no mapping allows updates. The caller holds the lock. */
    private fun updateUnlocked() {
        val c = config()
        if (c.worlds.isEmpty()) return
        val api = api(c)
        val claim = wire.decodeFromString<UpdateClaimResponse>(api.request("/api/v1/agent/update-jobs/claim", "POST")).job ?: return
        val assignments = wire.decodeFromString<List<Assignment>>(api.request("/api/v1/agent/assignments"))
        val assignment = assignments.find { it.serverId == claim.plan.serverId && it.generation == claim.plan.generation }
        val target =
            assignment?.mapping?.let { alias ->
                val mods = c.mappings[alias]
                val world = c.worlds[alias]
                if (mods != null && world != null) UpdateTarget(Path.of(mods), Path.of(world)) else null
            }
        val executor =
            UpdateExecutor(
                stateDir.resolve("updates"),
                { jobId, report -> api.request("/api/v1/agent/update-jobs/${uuid(jobId)}/reports", "POST", wire.encodeToString(report)) },
                { serverId -> scanUnlocked(serverId)[serverId] }
            )
        Files.createDirectories(stateDir.resolve("updates"))
        executor.run(claim, target)
    }

    /**
     * Performs one scan-and-upload pass under an exclusive lock.
     *
     * @param serverId Restrict the pass to one assigned server; all assignments otherwise.
     */
    @Command(name = "scan")
    fun scan(
        @Option(names = ["--server"]) serverId: String?
    ) {
        scanOnce(serverId)
    }

    /**
     * Runs one scan pass while holding an exclusive lock file in the state directory.
     *
     * The lock file is opened without following symlinks, and a second concurrent run fails immediately.
     *
     * @param serverId Restrict the pass to one assigned server; all assignments otherwise.
     */
    private fun scanOnce(serverId: String?) {
        exclusively { scanUnlocked(serverId) }
    }

    /** Runs an action while holding the agent lock, so a scan never sees a half-applied update. */
    private fun exclusively(action: () -> Unit) {
        Files.createDirectories(stateDir)
        val lockPath = stateDir.resolve("agent.lock")
        require(!Files.isSymbolicLink(lockPath))
        java.nio.channels.FileChannel.open(lockPath, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS).use { channel ->
            val lock = channel.tryLock() ?: error("Another scan or update is running")
            lock.use { action() }
        }
    }

    /**
     * Scans and uploads every assigned mapping; the caller must hold the scan lock.
     *
     * Rotates credentials that expire within a day, re-delivers a persisted pending snapshot of the same
     * generation, skips unchanged inventories, and only reports a scan as confirmed after the server
     * acknowledged the matching digest. Local files are only read, never executed or modified.
     *
     * @param serverId Restrict the pass to one assigned server; all assignments otherwise.
     * @return Scan ids uploaded in this pass, by server; unchanged inventories are absent.
     */
    private fun scanUnlocked(serverId: String?): Map<String, String> {
        var c = config()
        var api = api(c)
        if (Instant.parse(checkNotNull(c.credentials) { "Agent credentials are missing" }.expiresAt).isBefore(Instant.now().plusSeconds(86400))) {
            val credential = wire.decodeFromString<Credentials>(api.request("/api/v1/agent/credentials/rotate", "POST"))
            c = c.copy(credentials = credential)
            save(c)
            api = api(c)
        }
        val assignments = wire.decodeFromString<List<Assignment>>(api.request("/api/v1/agent/assignments"))
        // The server replaces what it knows with every heartbeat, so both carry the capabilities.
        val capabilities = assignments.filter { it.mapping in c.worlds }.associate { it.serverId to AgentCapability.entries.toSet() }
        api.request("/api/v1/agent/heartbeat", "POST", wire.encodeToString(Heartbeat(capabilities = capabilities)))
        val uploaded = mutableMapOf<String, String>()
        if (serverId != null) require(assignments.any { it.serverId == uuid(serverId) }) { "Server not assigned" }
        val confirmations = mutableListOf<ScanConfirmation>()
        for (assignment in assignments.filter { serverId == null || it.serverId == serverId }) {
            val mods = Path.of(c.mappings[assignment.mapping] ?: error("Assigned mapping is not configured locally"))
            val pendingFile = stateDir.resolve("pending-${assignment.serverId}.json")
            val progressFile = stateDir.resolve("progress-${assignment.serverId}.json")
            val progress = if (Files.exists(progressFile)) wire.decodeFromString<AgentProgress>(Files.readString(progressFile)) else null
            var pending = if (Files.exists(pendingFile)) wire.decodeFromString<PendingInventory>(Files.readString(pendingFile)) else null
            if (pending != null && pending.begin.generation != assignment.generation) {
                Files.delete(pendingFile)
                pending = null
            }
            if (pending == null) {
                val entries = Scanner(curseForgeHashes = true).scan(mods)
                val digest = inventoryDigest(entries)
                if (progress?.generation == assignment.generation && progress.digest == digest && progress.curseForgeHashes) {
                    confirmations += ScanConfirmation(assignment.serverId, assignment.generation, digest)
                    logger.info { "Unchanged inventory: ${assignment.serverId}" }
                    continue
                }
                pending =
                    PendingInventory(
                        SnapshotBegin(
                            assignment.serverId,
                            UUID.randomUUID().toString(),
                            assignment.generation,
                            if (progress?.generation == assignment.generation) progress.sequence + 1 else 1,
                            Instant.now().toString(),
                            digest,
                            entries.size
                        ),
                        entries
                    )
                secureWrite(pendingFile, wire.encodeToString(pending))
            }
            api.request("/api/v1/agent/snapshots", "POST", wire.encodeToString(pending.begin))
            val delivery = pending
            delivery.entries.forEachIndexed { index, entry -> api.request("/api/v1/agent/snapshots/${delivery.begin.scanId}/batches", "PUT", wire.encodeToString(SnapshotBatch(index, listOf(entry)))) }
            val ack = wire.decodeFromString<SnapshotAck>(api.request("/api/v1/agent/snapshots/${pending.begin.scanId}/commit", "POST"))
            require(ack.scanId == pending.begin.scanId && ack.digest == pending.begin.digest && ack.sequence == pending.begin.sequence)
            val hashed = pending.entries.all { it.curseForgeFingerprint != null }
            secureWrite(progressFile, wire.encodeToString(AgentProgress(assignment.generation, ack.sequence, ack.digest, ack.committedAt, hashed)))
            confirmations += ScanConfirmation(assignment.serverId, assignment.generation, ack.digest)
            Files.deleteIfExists(pendingFile)
            uploaded[assignment.serverId] = delivery.begin.scanId
            logger.info { "Committed inventory: ${assignment.serverId} revision ${ack.sequence}" }
        }
        api.request("/api/v1/agent/heartbeat", "POST", wire.encodeToString(Heartbeat(scans = confirmations, capabilities = capabilities)))
        secureWrite(stateDir.resolve("healthy-at"), Instant.now().toString())
        return uploaded
    }

    /**
     * Scans repeatedly until interrupted, retrying failed passes with capped exponential backoff and jitter.
     *
     * Pending inventories stay persisted between attempts, so retries re-deliver the same snapshot.
     * Gives up after eight consecutive failures so a supervisor can surface the problem. Between passes, update jobs are
     * picked up every 30 seconds when a mapping allows updates.
     *
     * @param interval Seconds between successful passes, within 30..86400.
     */
    @Command(name = "run")
    fun loop(
        @Option(names = ["--interval"], defaultValue = $$"${env:MODSYNC_SCAN_INTERVAL:-300}") interval: Long
    ) {
        require(interval in 30..86400)
        var failures = 0
        while (!Thread.currentThread().isInterrupted) {
            try {
                scanOnce(null)
                failures = 0
            } catch (e: Exception) {
                if (e is InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
                failures++
                reportFailure("Scan or delivery failed; persisted inventory retained (attempt $failures)", e)
            }
            if (failures >= 8) error("Retry budget exhausted; inspect credentials and connectivity before restarting")
            val delay = if (failures == 0) interval * 1000 else minOf(300000L, 1000L shl failures)
            pause(delay + Random.nextLong(0, maxOf(1L, delay / 10)))
        }
    }

    /** Logs a failure with its cause; a server that is restarting is expected and only worth an info line. */
    private fun reportFailure(what: String, error: Exception) {
        val (expected, line) = failureLine(what, error)
        if (expected) logger.info { line } else logger.warn { line }
    }

    /** Waits until the next scan, looking for update jobs on the way. A failed update is retried; it never stops the loop. */
    private fun pause(millis: Long) {
        var left = millis
        while (left > 0) {
            try {
                exclusively { updateUnlocked() }
            } catch (e: Exception) {
                if (e is InterruptedException) throw e
                reportFailure("Update job could not be processed", e)
            }
            val slice = minOf(left, UPDATE_POLL_MS)
            Thread.sleep(slice)
            left -= slice
        }
    }

    /** Fails when the last healthy scan cycle is older than the staleness window; intended for container health checks. */
    @Command(name = "status")
    fun status() {
        val at = Instant.parse(Files.readString(stateDir.resolve("healthy-at")))
        require(at.isAfter(Instant.now().minusSeconds(maxOf(900L, (System.getenv("MODSYNC_SCAN_INTERVAL")?.toLongOrNull() ?: 300L) * 3)))) { "Agent heartbeat is stale" }
        println("Last healthy cycle: $at")
    }

    /** Verifies identity pinning, authentication and that every configured mapping is an existing directory, without uploading anything. */
    @Command(name = "doctor")
    fun doctor() {
        val c = config()
        api(c).request("/api/v1/agent/assignments")
        c.mappings.values.forEach { require(Files.isDirectory(Path.of(it))) }
        println("TLS, identity, authentication and configured mappings passed")
    }
}

/**
 * Runs the agent command line; failures are logged without details and mapped to exit code 1.
 *
 * @param args Command-line arguments passed to the Picocli parser.
 */
fun main(args: Array<String>) {
    val cli = CommandLine(Agent())
    cli.setExecutionExceptionHandler { ex, _, _ ->
        logger.error { commandFailureLine(ex) }
        1
    }
    exitProcess(cli.execute(*args))
}

/**
 * Builds the log line for a failed one-shot agent command.
 *
 * A corrupt or unreadable JAR carries a sanitized, actionable message and is shown as is; every other failure
 * stays generic so no internal detail leaks.
 *
 * @param error Why the command failed.
 * @return One line for the log.
 */
internal fun commandFailureLine(error: Throwable): String =
    if (error is JarScanException) {
        "Agent command failed: ${error.message}"
    } else {
        "Agent command failed: ${error.javaClass.simpleName}; inspect configuration and server status"
    }

/**
 * Builds the log line for a failed step of the agent loop.
 *
 * @param what The step that failed.
 * @param error Why it failed.
 * @return True with a short "server unavailable" line when a retry will normally cure it, false with the real cause otherwise.
 */
internal fun failureLine(what: String, error: Exception): Pair<Boolean, String> =
    if (isServerUnavailable(error)) {
        true to "$what: server unavailable, retrying (${failureReason(error)})"
    } else if (error is JarScanException) {
        // Already sanitized, single-line and bounded; failureReason would cut the recovery action at 300 characters.
        false to "$what: JarScanException: ${error.message}"
    } else {
        false to "$what: ${failureReason(error)}"
    }
