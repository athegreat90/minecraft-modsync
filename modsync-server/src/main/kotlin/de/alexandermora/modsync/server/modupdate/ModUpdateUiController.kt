package de.alexandermora.modsync.server.modupdate

import de.alexandermora.modsync.domain.uuid
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.common.MaintenanceMode
import de.alexandermora.modsync.server.common.actor
import de.alexandermora.modsync.server.ui.api.Ack
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * Mod update pages of the administration UI; the dashboard filter chain requires an ADMIN session and CSRF token.
 *
 * @property updates Update checks.
 * @property maintenance Rejects changes during maintenance.
 * @property audit Audit trail.
 */
@RestController
@RequestMapping("/ui/api/servers/{id}/mod-updates")
class ModUpdateUiController(
    private val updates: ModUpdateService,
    private val maintenance: MaintenanceMode,
    private val audit: AuditService
) {
    /**
     * Returns the stored result of the last check.
     *
     * @param id Server UUID (path).
     * @return Update state; 404 for an unknown server.
     */
    @GetMapping
    fun view(
        @PathVariable id: String
    ): ModUpdateView = updates.view(uuid(id))

    /**
     * Starts a check in the background; poll [view] until `checking` is false.
     *
     * @param id Server UUID (path).
     * @param request Whether to ignore cached provider answers.
     * @return Acknowledgement (202); 409 during maintenance or without an accepted inventory.
     */
    @PostMapping("/check")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun check(
        @PathVariable id: String,
        @RequestBody request: ModUpdateCheckRequest
    ): Ack {
        maintenance.requireWritable()
        val server = uuid(id)
        if (updates.requestCheck(server, request.force)) audit.record(actor(), "mod-update-check-requested", server)
        return Ack
    }
}
