package de.alexandermora.modsync.domain

import kotlinx.serialization.Serializable
import java.time.Instant

/** What an update check established about one installed file. Only [UPDATE_AVAILABLE] can be installed automatically. */
@Serializable
enum class UpdateStatus {
    UPDATE_AVAILABLE,
    UP_TO_DATE,
    NO_COMPATIBLE_VERSION,
    PROVIDER_NOT_FOUND,
    PROVIDER_UNAVAILABLE,
    PROVIDER_DISABLED,
    PROVIDER_UNAUTHORIZED,
    PROVIDER_RATE_LIMITED,
    MANUAL_DOWNLOAD_REQUIRED,
    USER_CREATED_EXCLUDED,
    DEPENDENCY_CONFLICT,
    DOWNGRADE_BLOCKED,
    STALE_INVENTORY,
    AGENT_UNSUPPORTED,
    MANUAL_REVIEW_REQUIRED,
    ERROR
}

/** Maturity a provider declares for a release. */
@Serializable
enum class ReleaseType { RELEASE, BETA, ALPHA }

/** Which releases may be selected without the administrator asking for one of them. */
@Serializable
enum class ReleaseChannel(
    private val allowed: Set<ReleaseType>
) {
    STABLE_ONLY(setOf(ReleaseType.RELEASE)),
    STABLE_AND_BETA(setOf(ReleaseType.RELEASE, ReleaseType.BETA)),
    ALL_COMPATIBLE(ReleaseType.entries.toSet());

    /** Whether releases of [type] belong to this channel. */
    fun allows(type: ReleaseType): Boolean = type in allowed
}

/**
 * One file a provider published.
 *
 * @property versionId Provider-qualified version id, as in [Artifact.versionId].
 * @property version Version number the provider declares, or null when it declares none.
 * @property type Declared maturity.
 * @property publishedAt ISO-8601 publication time.
 * @property fileName File name the provider publishes.
 * @property size File size in bytes.
 * @property sha512 Expected hash, or null when the provider publishes none (then it cannot be installed automatically).
 * @property url Download address, or null when the file has to be downloaded by hand.
 * @property pageUrl Official page of the file, or null.
 * @property dependencies Declared dependencies.
 * @property changelog Provider text, untrusted.
 */
@Serializable
data class ModRelease(
    val versionId: String,
    val version: String?,
    val type: ReleaseType,
    val publishedAt: String,
    val fileName: String,
    val size: Long,
    val sha512: String? = null,
    val url: String? = null,
    val pageUrl: String? = null,
    val dependencies: List<Dependency> = emptyList(),
    val changelog: String? = null
)

/**
 * Releases that are newer than the installed one.
 *
 * @property status Outcome of the comparison.
 * @property newer Releases that are certainly newer, newest first.
 */
data class UpdateSelection(
    val status: UpdateStatus,
    val newer: List<ModRelease> = emptyList()
) {
    /** Newest stable update. */
    val stable: ModRelease? get() = newer.firstOrNull { it.type == ReleaseType.RELEASE }

    /** Newest alpha or beta that is newer than [stable]. */
    val prerelease: ModRelease? get() = newer.firstOrNull()?.takeIf { it.type != ReleaseType.RELEASE }

    /** The release to preselect under [channel]: a stable one whenever there is one. */
    fun recommended(channel: ReleaseChannel): ModRelease? = stable ?: newer.firstOrNull { channel.allows(it.type) }
}

private enum class Age { NEWER, OLDER, UNCLEAR }

/**
 * Decides which candidates are updates of an installed release.
 *
 * A candidate is newer only when it was published later and its version number does not say otherwise. Whenever date and
 * version disagree, are equal or cannot be ordered, the result asks for a person instead of guessing.
 *
 * @param installed The release that is installed.
 * @param candidates Releases of the same project that fit the server's Minecraft version and loader.
 * @param minecraft Server Minecraft version, ignored when it is repeated inside version numbers.
 * @param dateOnly True for a provider without version numbers, whose releases are ordered by date alone.
 * @return The newer releases, or why there are none.
 */
fun selectUpdate(
    installed: ModRelease,
    candidates: List<ModRelease>,
    minecraft: String,
    dateOnly: Boolean = false
): UpdateSelection {
    if (candidates.isEmpty()) return UpdateSelection(UpdateStatus.NO_COMPATIBLE_VERSION)
    val others = candidates.filter { it.versionId != installed.versionId }
    val ages = others.associateWith { ageOf(it, installed, minecraft, dateOnly) }
    val newer =
        ages
            .filterValues { it == Age.NEWER }
            .keys
            .sortedWith(compareByDescending<ModRelease> { instant(it.publishedAt) }.thenByDescending { it.versionId })
    val status =
        when {
            newer.isNotEmpty() -> UpdateStatus.UPDATE_AVAILABLE
            Age.UNCLEAR in ages.values -> UpdateStatus.MANUAL_REVIEW_REQUIRED
            others.size == candidates.size -> UpdateStatus.DOWNGRADE_BLOCKED
            else -> UpdateStatus.UP_TO_DATE
        }
    return UpdateSelection(status, newer)
}

private fun ageOf(
    candidate: ModRelease,
    installed: ModRelease,
    minecraft: String,
    dateOnly: Boolean
): Age {
    val published = instant(candidate.publishedAt)
    val reference = instant(installed.publishedAt)
    if (published == null || reference == null || published == reference) return Age.UNCLEAR
    val later = published.isAfter(reference)
    if (dateOnly) return if (later) Age.NEWER else Age.OLDER
    val mine = comparableVersion(candidate.version, minecraft)
    val theirs = comparableVersion(installed.version, minecraft)
    val order = if (mine == null || theirs == null) VersionOrder.INCOMPARABLE else mine.order(theirs)
    return when {
        later -> if (order == VersionOrder.NEWER) Age.NEWER else Age.UNCLEAR

        // Published earlier and nothing claims it is higher: it is simply old.
        else -> if (order == VersionOrder.NEWER) Age.UNCLEAR else Age.OLDER
    }
}

private fun instant(text: String): Instant? = runCatching { Instant.parse(text) }.getOrNull()

private val loaderNames = Regex("(?i)neoforge|forge|fabric|quilt")
private val notVersionText = Regex("[^A-Za-z0-9.]+")

/** The part of a provider version number that orders releases: without loader names and the Minecraft version. */
private fun comparableVersion(
    raw: String?,
    minecraft: String
): ModVersion? {
    if (raw == null) return null
    val game = Regex("(?i)(?<![0-9.])(mc)?${Regex.escape(minecraft)}(?!\\.?[0-9])|mc(?=[-_+]|$)")
    return ModVersion.parse(
        raw
            .replace(game, " ")
            .replace(loaderNames, " ")
            .replace(notVersionText, "-")
            .trim('-', '.')
    )
}
