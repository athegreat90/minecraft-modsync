package de.alexandermora.modsync.server.usercreated

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.ModVersion
import de.alexandermora.modsync.domain.VersionRange
import java.security.MessageDigest

/** Scope of a registration that applies to every server. */
const val GLOBAL_SCOPE = "global"

/**
 * A scanned file that matches an enabled user-created registration.
 *
 * @property registrationId Matched registration.
 * @property classification Classification set on the registration, if any.
 * @property artifact Manual artifact (no download URL), or null when the jar's declared Minecraft range rules the server out.
 */
data class UserCreatedMatch(val registrationId: Long, val classification: Classification?, val artifact: Artifact?)

/** Finds the scanned files an administrator registered as their own mods; those are never looked up externally. */
fun interface UserCreatedLookup {
    /**
     * Matches a server's scanned entries.
     *
     * @param serverId Server UUID.
     * @param entries Scanned entries.
     * @return Matches keyed by exact hash; unregistered files are absent.
     */
    fun match(serverId: String, entries: List<ModEntry>): Map<String, UserCreatedMatch>

    /**
     * Matches like [match], but records nothing. An implementation whose [match] records what it saw must override this.
     *
     * @param serverId Server UUID.
     * @param entries Scanned entries.
     * @return Matches keyed by exact hash; unregistered files are absent.
     */
    fun matchWithoutRecording(serverId: String, entries: List<ModEntry>): Map<String, UserCreatedMatch> = match(serverId, entries)
}

/**
 * Names the mods a scanned file declares.
 *
 * @param entry Scanned file.
 * @return Distinct mod ids in sorted order; empty when the file declares none.
 */
fun declaredModIds(entry: ModEntry): List<String> =
    entry.modIds
        .ifEmpty { entry.mods.map { it.id } }
        .filter { it.isNotBlank() }
        .distinct()
        .sorted()

/**
 * Builds the identity of a user-created mod. File name, build and hash are deliberately left out.
 *
 * @param loader Mod loader.
 * @param modIds Declared mod ids in any order.
 * @return Lower-case hex SHA-256.
 */
fun identityKey(loader: String, modIds: Collection<String>): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest((listOf(loader.lowercase()) + modIds.distinct().sorted()).joinToString("\n").toByteArray())
        .toHexString()

/**
 * Builds the match for one scanned file.
 *
 * A jar that declares no Minecraft range is accepted (the scanner records none for Fabric); a declared range must
 * demonstrably include the server version.
 *
 * @param registrationId Matched registration.
 * @param classification Registration classification.
 * @param entry Scanned file.
 * @param minecraft Server Minecraft version.
 * @param loader Server loader.
 * @return The match, without an artifact when compatibility cannot be established from a declared range.
 */
fun userCreatedMatch(registrationId: Long, classification: Classification?, entry: ModEntry, minecraft: String, loader: String): UserCreatedMatch {
    val version = ModVersion.parse(minecraft)
    val compatible = entry.mods.mapNotNull { it.minecraftRange }.all { version != null && VersionRange.parse(it)?.contains(version) == true }
    val artifact =
        Artifact(
            "user-created:$registrationId",
            "local-${entry.sha512.take(12)}",
            entry.fileName,
            entry.sha512,
            entry.size,
            url = null,
            minecraftVersions = setOf(minecraft),
            loaders = setOf(loader),
            classification = classification ?: Classification.UNKNOWN,
            mods = entry.mods
        )
    return UserCreatedMatch(registrationId, classification, artifact.takeIf { compatible })
}
