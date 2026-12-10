package de.alexandermora.modsync.server.publication

import de.alexandermora.modsync.curseforge.CurseForge
import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.server.config.CurseForgeProvider
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.stereotype.Component

internal const val NO_FINGERPRINT = "Modrinth does not know this file and the scanner agent sent no CurseForge fingerprint; upgrade the agent"
internal const val AMBIGUOUS = "Several CurseForge projects publish this exact file; review it manually"

/**
 * Identifies files through Modrinth and asks CurseForge only about those Modrinth answered it does not know. A file
 * Modrinth could not be asked about is retried later, because settling for CurseForge would lose its download for good.
 *
 * @param modrinth Modrinth API client.
 * @property curseForge The optional CurseForge integration.
 */
@Component
class ProviderArtifactResolver(
    modrinth: Modrinth,
    private val curseForge: CurseForgeProvider
) : ArtifactResolver {
    private val logger = KotlinLogging.logger {}
    private val first = ModrinthArtifactResolver(modrinth)

    override fun resolve(files: List<ModEntry>): Map<String, Resolution> {
        val answers = first.resolve(files.map { it.sha512 })
        val client = curseForge.client ?: return answers
        val unknown = files.filter { answers[it.sha512] == Resolution.NotFound }
        return answers + fallback(client, unknown)
    }

    /** What CurseForge says about files Modrinth does not know. */
    private fun fallback(
        client: CurseForge,
        files: List<ModEntry>
    ): Map<String, Resolution> {
        val (askable, outdated) = files.partition { it.sha1 != null && it.curseForgeFingerprint != null }
        val asked =
            if (askable.isEmpty()) {
                emptyMap()
            } else {
                runCatching {
                    val found = client.identify(askable)
                    askable.associate { it.sha512 to resolution(found[it.sha512].orEmpty()) }
                }.getOrElse { error ->
                    // An outage, a refused key or an unusable answer proves nothing about the files.
                    logger.warn(error) { "CurseForge lookup failed for ${askable.size} files" }
                    askable.associate { it.sha512 to Resolution.TemporarilyUnavailable }
                }
            }
        return asked + outdated.associate { it.sha512 to Resolution.Unverified(NO_FINGERPRINT) }
    }

    /** Turns the projects that publish one file into a resolution; only a single one identifies it. */
    private fun resolution(projects: List<Artifact>): Resolution =
        when (projects.size) {
            0 -> Resolution.NotFound
            1 -> Resolution.Identified(projects.single())
            else -> Resolution.Unverified(AMBIGUOUS)
        }
}
