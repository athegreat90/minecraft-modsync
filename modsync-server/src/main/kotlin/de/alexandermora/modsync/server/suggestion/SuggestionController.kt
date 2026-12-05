package de.alexandermora.modsync.server.suggestion

import de.alexandermora.modsync.server.common.MaintenanceMode
import de.alexandermora.modsync.server.common.actor
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Dashboard API of the hints for one unidentified file. Served by the dashboard security chain: ADMIN session, CSRF
 * token on writes.
 *
 * @property service Suggestions.
 * @property maintenance Maintenance switch.
 */
@RestController
@RequestMapping("/ui/api/servers/{id}/entries/{sha512}/suggestions")
class SuggestionController(
    private val service: SuggestionService,
    private val maintenance: MaintenanceMode
) {
    /**
     * Searches Modrinth for likely projects.
     *
     * @param id Server UUID (path).
     * @param sha512 File hash (path).
     * @return The candidates.
     */
    @GetMapping
    fun suggestions(
        @PathVariable id: String,
        @PathVariable sha512: String
    ): Suggestions = service.suggestions(id, sha512)

    /**
     * Asks Claude to compare the candidates; sends file details to Anthropic and is billed.
     *
     * @param id Server UUID (path).
     * @param sha512 File hash (path).
     * @return Claude's pick, or none; 409 during maintenance.
     */
    @PostMapping("/advice")
    fun advise(
        @PathVariable id: String,
        @PathVariable sha512: String
    ): Advice {
        maintenance.requireWritable()
        return service.advise(actor(), id, sha512)
    }
}
