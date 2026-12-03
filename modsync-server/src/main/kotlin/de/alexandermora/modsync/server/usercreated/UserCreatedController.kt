package de.alexandermora.modsync.server.usercreated

import de.alexandermora.modsync.domain.uuid
import de.alexandermora.modsync.server.common.MaintenanceMode
import de.alexandermora.modsync.server.common.actor
import de.alexandermora.modsync.server.publication.AutoPublicationService
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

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
     * @return One page of registrations.
     */
    @GetMapping
    fun list(
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) server: String?,
        @RequestParam(required = false) enabled: Boolean?,
        @RequestParam(defaultValue = "0") page: Int
    ): List<UserCreatedMod> = registry.search(q, server?.let(::uuid), enabled, page)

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
