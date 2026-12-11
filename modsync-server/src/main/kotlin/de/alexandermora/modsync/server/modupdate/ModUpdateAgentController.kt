package de.alexandermora.modsync.server.modupdate

import de.alexandermora.modsync.protocol.UpdateClaimResponse
import de.alexandermora.modsync.protocol.UpdateReport
import de.alexandermora.modsync.server.common.acknowledged
import de.alexandermora.modsync.server.common.actor
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * How an agent receives update jobs and reports on them. The security filter chain requires the AGENT role, and the
 * agent only ever asks: the server never connects to it.
 *
 * @property jobs Job lifecycle.
 */
@RestController
@RequestMapping("/api/v1/agent/update-jobs")
class ModUpdateAgentController(
    private val jobs: ModUpdateJobs
) {
    /**
     * Hands out the agent's unfinished job.
     *
     * @return The job, or an empty answer when there is nothing to do.
     */
    @PostMapping("/claim")
    fun claim(): UpdateClaimResponse = UpdateClaimResponse(jobs.claim(actor()))

    /**
     * Records progress of a claimed job.
     *
     * @param id Job UUID (path).
     * @param report Fence, state and progress.
     * @return Always `true`; 409 means the agent must stop working on this job.
     */
    @PostMapping("/{id}/reports")
    fun report(
        @PathVariable id: String,
        @RequestBody report: UpdateReport
    ): Boolean = acknowledged { jobs.report(actor(), id, report) }
}
