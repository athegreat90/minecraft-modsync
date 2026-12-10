package de.alexandermora.modsync.domain

/**
 * Public mod platform that vouches for an artifact.
 *
 * Derived from the artifact and never serialized, so adding a provider cannot break older clients.
 */
enum class ModProvider { MODRINTH, CURSEFORGE, UNKNOWN }

/** Namespace of CurseForge project and file ids. Modrinth ids cannot contain a colon, so they never collide. */
const val CURSEFORGE_ID_PREFIX = "curseforge:"

/**
 * Namespaces a numeric CurseForge project or file id.
 *
 * @param id CurseForge id.
 * @return The id as it is stored and published.
 */
fun curseForgeId(id: Long): String = "$CURSEFORGE_ID_PREFIX$id"

/**
 * Provider of an artifact, also for records written before providers existed: only Modrinth artifacts ever had a
 * download URL, and the ones without it were manual files nobody verified.
 */
val Artifact.provider: ModProvider
    get() =
        when {
            projectId.startsWith(CURSEFORGE_ID_PREFIX) -> ModProvider.CURSEFORGE
            url != null -> ModProvider.MODRINTH
            else -> ModProvider.UNKNOWN
        }
