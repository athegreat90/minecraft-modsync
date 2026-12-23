package de.alexandermora.modsync.server.ui.api

import de.alexandermora.modsync.domain.uuid
import de.alexandermora.modsync.server.common.MaintenanceMode
import de.alexandermora.modsync.server.common.actor
import de.alexandermora.modsync.server.common.providerEndpoint
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Manual publication for the administration UI; the dashboard filter chain requires an ADMIN session and CSRF token.
 *
 * Both calls ask mod providers, so both answer their failures with the typed provider codes, and both are refused during
 * maintenance.
 *
 * @property publications Builds previews and publishes confirmed ones.
 * @property maintenance Maintenance switch.
 */
@RestController
@RequestMapping("/ui/api/servers/{id}/manual-publication")
class ManualPublicationController(
    private val publications: ManualPublicationService,
    private val maintenance: MaintenanceMode
) {
    /**
     * Shows what publishing the accepted inventory would do, without publishing anything.
     *
     * @param id Server UUID (path).
     * @return The preview, with blockers instead of a preview id when it cannot be published; 404 for an unknown server, 409
     *   without an accepted inventory.
     */
    @PostMapping("/preview")
    fun preview(
        @PathVariable id: String
    ): ManualPreview {
        maintenance.requireWritable()
        return providerEndpoint { publications.preview(uuid(id)) }
    }

    /**
     * Publishes exactly the confirmed preview as the next immutable revision.
     *
     * @param id Server UUID (path).
     * @param request The confirmed preview.
     * @return The new revision; 409 `PREVIEW_STALE` when anything the preview was built from changed, 409
     *   `PUBLICATION_BLOCKED` or 503 `PROVIDER_UNAVAILABLE` when the files cannot be published now. A refusal writes nothing.
     */
    @PostMapping("/publish")
    fun publish(
        @PathVariable id: String,
        @RequestBody request: ManualPublishRequest
    ): ManualPublished {
        maintenance.requireWritable()
        return providerEndpoint { publications.publish(actor(), uuid(id), request.previewId) }
    }
}
