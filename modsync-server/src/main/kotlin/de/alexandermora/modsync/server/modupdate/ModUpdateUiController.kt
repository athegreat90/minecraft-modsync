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
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/**
 * Mod update pages of the administration UI; the dashboard filter chain requires an ADMIN session and CSRF token.
 *
 * @property updates Update checks.
 * @property plans Dry runs.
 * @property jobs Approved updates and rollbacks.
 * @property maintenance Rejects changes during maintenance.
 * @property audit Audit trail.
 */
@RestController
@RequestMapping("/ui/api/servers/{id}/mod-updates")
class ModUpdateUiController(
    private val updates: ModUpdateService,
    private val plans: ModUpdatePlans,
    private val jobs: ModUpdateJobs,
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

    /**
     * Dry run of a selection; no Minecraft file is touched.
     *
     * @param id Server UUID (path).
     * @param request Selected updates and accepted release types.
     * @return A plan that can be approved, or the reasons there is none.
     */
    @PostMapping("/plans")
    fun preview(
        @PathVariable id: String,
        @RequestBody request: ModUpdatePlanRequest
    ): ModUpdatePreview {
        maintenance.requireWritable()
        return plans.preview(actor(), uuid(id), request)
    }

    /**
     * Lists the server's jobs and whether it accepts new ones.
     *
     * @param id Server UUID (path).
     * @return Settings and newest jobs; 404 for an unknown server.
     */
    @GetMapping("/jobs")
    fun jobs(
        @PathVariable id: String
    ): ModUpdateJobsView = jobs.view(uuid(id))

    /**
     * Allows or forbids updates of this server.
     *
     * @param id Server UUID (path).
     * @param request New setting.
     * @return Acknowledgement.
     */
    @PutMapping("/enabled")
    fun setAllowed(
        @PathVariable id: String,
        @RequestBody request: ModUpdateEnableRequest
    ): Ack = write { jobs.setAllowed(actor(), uuid(id), request.enabled) }

    /**
     * Approves a previewed plan.
     *
     * @param id Server UUID (path).
     * @param request Plan and idempotency key.
     * @return The job (202); 409 when the plan no longer matches the server or another job is unfinished.
     */
    @PostMapping("/jobs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun approve(
        @PathVariable id: String,
        @RequestBody request: ModUpdateJobRequest
    ): ModUpdateJobCreated {
        maintenance.requireWritable()
        return ModUpdateJobCreated(jobs.create(actor(), uuid(id), request.planId, request.idempotencyKey))
    }

    /**
     * Restores the files the latest update replaced.
     *
     * @param id Server UUID (path).
     * @param jobId Update to undo (path).
     * @param request Idempotency key.
     * @return The rollback job (202); 409 when that update can no longer be undone.
     */
    @PostMapping("/jobs/{jobId}/rollback")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun rollback(
        @PathVariable id: String,
        @PathVariable jobId: String,
        @RequestBody request: ModUpdateRollbackRequest
    ): ModUpdateJobCreated {
        maintenance.requireWritable()
        return ModUpdateJobCreated(jobs.rollback(actor(), uuid(id), uuid(jobId), request.idempotencyKey))
    }

    /**
     * Cancels a job that has not changed any file.
     *
     * @param id Server UUID (path).
     * @param jobId Job (path).
     * @return Acknowledgement; 409 once files may be changing.
     */
    @PostMapping("/jobs/{jobId}/cancel")
    fun cancel(
        @PathVariable id: String,
        @PathVariable jobId: String
    ): Ack = write { jobs.cancel(actor(), uuid(id), jobId) }

    /**
     * Closes a job that needs a person, after the administrator checked the mods directory.
     *
     * @param id Server UUID (path).
     * @param jobId Job (path).
     * @return Acknowledgement; 409 while the agent is still working on it.
     */
    @PostMapping("/jobs/{jobId}/close")
    fun close(
        @PathVariable id: String,
        @PathVariable jobId: String
    ): Ack = write { jobs.close(actor(), uuid(id), jobId) }

    private fun write(command: () -> Unit): Ack {
        maintenance.requireWritable()
        command()
        return Ack
    }
}
