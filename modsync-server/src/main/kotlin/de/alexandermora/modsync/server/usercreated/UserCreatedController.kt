package de.alexandermora.modsync.server.usercreated

import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.uuid
import de.alexandermora.modsync.server.common.MaintenanceMode
import de.alexandermora.modsync.server.common.actor
import de.alexandermora.modsync.server.publication.AutoPublicationService
import de.alexandermora.modsync.server.ui.api.Problem
import kotlinx.serialization.Serializable
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.server.ResponseStatusException

private const val BULK_LIMIT = 100

/**
 * One file of a bulk registration.
 *
 * @property sha512 Hash of a file in the server's accepted inventory.
 * @property displayName Name for its registration.
 */
@Serializable
data class BulkFile(val sha512: String, val displayName: String)

/**
 * Registers several files with shared details.
 *
 * @property serverId Server whose accepted inventory contains the files.
 * @property files At most 100 files.
 * @property global Whether the registrations apply to every server with the same loader.
 * @property classification Classification shared by all of them.
 */
@Serializable
data class BulkRegister(val serverId: String, val files: List<BulkFile>, val global: Boolean = false, val classification: Classification? = null)

/**
 * A file a bulk registration refused.
 *
 * @property sha512 File hash.
 * @property reason Why it was refused.
 */
@Serializable
data class BulkFailure(val sha512: String, val reason: String)

/**
 * Outcome of a bulk registration.
 *
 * @property registered Files registered or already registered with the same details.
 * @property failures Files refused.
 */
@Serializable
data class BulkResult(val registered: Int, val failures: List<BulkFailure>)

/** Reports why the registry refused a request, in the form the administration UI shows. */
@RestControllerAdvice(assignableTypes = [UserCreatedController::class])
@Order(Ordered.HIGHEST_PRECEDENCE)
class UserCreatedProblems {
    /**
     * Maps a refusal to its status and reason.
     *
     * @param refusal Refused request.
     * @return `{"code","message"}`, or the bare status when there is no reason.
     */
    @ExceptionHandler(ResponseStatusException::class)
    fun refused(refusal: ResponseStatusException): ResponseEntity<Problem> {
        val reason = refusal.reason ?: return ResponseEntity.status(refusal.statusCode).build()
        return ResponseEntity.status(refusal.statusCode).body(Problem("REFUSED", reason))
    }
}

/**
 * Dashboard API of the user-created mods registry.
 *
 * Served by the dashboard security chain: ADMIN session, CSRF token on writes. Writes are rejected during maintenance
 * and trigger a new publication evaluation of the affected servers after the change is committed.
 *
 * @property registry Registry service.
 * @property autoPublication Automatic publication.
 * @property maintenance Maintenance switch.
 */
@RestController
@RequestMapping("/ui/api/user-created-mods")
class UserCreatedController(
    private val registry: UserCreatedService,
    private val autoPublication: AutoPublicationService,
    private val maintenance: MaintenanceMode
) {
    /**
     * Searches registrations.
     *
     * @param q Text matched against name and mod ids.
     * @param server Only this server's own registrations.
     * @param enabled Filter by state.
     * @param page Zero-based page of 50.
     * @param sort `name` or `updated`.
     * @return One page of registrations.
     */
    @GetMapping
    fun list(
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) server: String?,
        @RequestParam(required = false) enabled: Boolean?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "name") sort: String
    ): List<UserCreatedMod> = registry.search(q, server?.let(::uuid), enabled, page, sort)

    /**
     * Counts registrations.
     *
     * @return Total and enabled registrations.
     */
    @GetMapping("/summary")
    fun summary(): UserCreatedSummary = registry.summary()

    /**
     * Registers several files of a server's accepted inventory, each on its own.
     *
     * @param request Files and the details they share.
     * @return How many were registered and why the others were refused.
     */
    @PostMapping("/bulk")
    fun bulk(
        @RequestBody request: BulkRegister
    ): BulkResult {
        maintenance.requireWritable()
        require(request.files.size in 1..BULK_LIMIT)
        val snapshots = linkedSetOf<String>()
        val failures =
            request.files.mapNotNull { file ->
                try {
                    val details = RegisterUserCreated(request.serverId, file.sha512, file.displayName, request.global, request.classification)
                    snapshots += registry.register(actor(), details).snapshots
                    null
                } catch (refusal: ResponseStatusException) {
                    BulkFailure(file.sha512, refusal.reason ?: "Refused")
                } catch (_: IllegalArgumentException) {
                    BulkFailure(file.sha512, "Invalid file or details")
                }
            }
        snapshots.forEach(autoPublication::onSnapshotCommitted)
        return BulkResult(request.files.size - failures.size, failures)
    }

    /**
     * Reads one registration.
     *
     * @param id Registration id.
     * @return The registration.
     */
    @GetMapping("/{id}")
    fun read(
        @PathVariable id: Long
    ): UserCreatedMod = registry.get(id)

    /**
     * Registers a scanned file as a user-created mod.
     *
     * @param request File and description.
     * @return The new or already existing registration.
     */
    @PostMapping
    fun register(
        @RequestBody request: RegisterUserCreated
    ): UserCreatedMod = write { registry.register(actor(), request) }

    /**
     * Changes a registration.
     *
     * @param id Registration id.
     * @param request Fields to change.
     * @return The updated registration.
     */
    @PatchMapping("/{id}")
    fun update(
        @PathVariable id: Long,
        @RequestBody request: UpdateUserCreated
    ): UserCreatedMod = write { registry.update(actor(), id, request) }

    /**
     * Stops a registration from applying without removing it.
     *
     * @param id Registration id.
     * @return The disabled registration.
     */
    @PostMapping("/{id}/disable")
    fun disable(
        @PathVariable id: Long
    ): UserCreatedMod = write { registry.update(actor(), id, UpdateUserCreated(enabled = false)) }

    /**
     * Removes a registration.
     *
     * @param id Registration id.
     * @return The removed registration.
     */
    @DeleteMapping("/{id}")
    fun remove(
        @PathVariable id: Long
    ): UserCreatedMod = write { registry.remove(actor(), id) }

    private fun write(change: () -> RegistryChange): UserCreatedMod {
        maintenance.requireWritable()
        val result = change()
        result.snapshots.forEach(autoPublication::onSnapshotCommitted)
        return result.mod
    }
}
