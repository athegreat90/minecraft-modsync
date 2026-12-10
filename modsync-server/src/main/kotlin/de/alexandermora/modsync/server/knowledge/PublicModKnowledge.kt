package de.alexandermora.modsync.server.knowledge

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.domain.ModProvider
import de.alexandermora.modsync.domain.provider
import de.alexandermora.modsync.protocol.wire
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.Table
import kotlinx.serialization.encodeToString
import org.hibernate.Length
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import java.io.Serializable
import java.time.Instant

/**
 * Composite key of [PublicModIdentity].
 *
 * @property sha512 Artifact SHA-512.
 * @property serverId Server UUID.
 */
class PublicModIdentityId(var sha512: String = "", var serverId: String = "") : Serializable {
    override fun equals(other: Any?) = other is PublicModIdentityId && other.sha512 == sha512 && other.serverId == serverId

    override fun hashCode() = 31 * sha512.hashCode() + serverId.hashCode()

    private companion object {
        const val serialVersionUID = 1L
    }
}

/**
 * A Modrinth-verified artifact one server has published.
 *
 * @property sha512 Artifact SHA-512.
 * @property serverId Server that published it.
 * @property projectId Modrinth project.
 * @property versionId Modrinth version.
 * @property classification Classification name that server published.
 * @property provenance Why it had that classification.
 * @property artifact JSON of the Modrinth metadata, without classification, evidence or inventory mods.
 * @property verifiedAt Time of the latest publication.
 */
@Entity
@Table(name = "public_mod_identity")
@IdClass(PublicModIdentityId::class)
class PublicModIdentity(
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(length = 128) var sha512: String = "",
    @Id @JdbcTypeCode(SqlTypes.CHAR) @Column(name = "server_id", length = 36) var serverId: String = "",
    @Column(name = "project_id", nullable = false, length = 128) var projectId: String = "",
    @Column(name = "version_id", nullable = false, length = 128) var versionId: String = "",
    @Column(nullable = false, length = 30) var classification: String = "",
    @Column(nullable = false, length = 1000) var provenance: String = "",
    @Column(nullable = false, length = Length.LONG32) var artifact: String = "",
    @Column(name = "verified_at", nullable = false) var verifiedAt: Instant = Instant.EPOCH
)

/** Repository of [PublicModIdentity] rows. */
@Repository
interface PublicModIdentityRepository : JpaRepository<PublicModIdentity, PublicModIdentityId> {
    /** Records of any server for the given hashes. */
    fun findBySha512In(hashes: Collection<String>): List<PublicModIdentity>

    /** Which of the hashes are recorded, without loading their metadata. */
    @Query("select distinct i.sha512 from PublicModIdentity i where i.sha512 in :hashes")
    fun recorded(
        @Param("hashes") hashes: Collection<String>
    ): List<String>

    /** Records of one server for the given hashes. */
    fun findByServerIdAndSha512In(
        serverId: String,
        hashes: Collection<String>
    ): List<PublicModIdentity>

    /** Records of any server for the given projects. */
    fun findByProjectIdIn(projects: Collection<String>): List<PublicModIdentity>
}

/** What earlier publications established about public mods. */
interface PublicModKnowledge {
    /**
     * Looks up exact files already verified.
     *
     * @param hashes Artifact SHA-512 digests.
     * @return Provider metadata (classification UNKNOWN, no evidence) by hash; other hashes are absent.
     */
    fun verified(hashes: List<String>): Map<String, Artifact>

    /**
     * Tells which exact files are verified, without reading their metadata.
     *
     * @param hashes Artifact SHA-512 digests.
     * @return The verified ones.
     */
    fun verifiedHashes(hashes: List<String>): Set<String>

    /**
     * Collects every classification published for projects, across servers.
     *
     * @param projects Provider project ids.
     * @return Distinct classifications by project; projects never published are absent.
     */
    fun classifications(projects: Set<String>): Map<String, Set<Classification>>

    /**
     * Remembers the artifacts of a published manifest that come from a provider; manual ones from no provider are never
     * recorded.
     *
     * @param manifest The published manifest.
     */
    fun record(manifest: Manifest)

    /**
     * Remembers artifacts a preview validated for a server, whether or not a new manifest is published for them, so a
     * server-only update is not forgotten. Artifacts from no provider and UNKNOWN classifications are never recorded.
     *
     * @param serverId Server UUID.
     * @param artifacts Validated artifacts with their classification.
     */
    fun recordVerified(serverId: String, artifacts: List<Artifact>)
}

/**
 * [PublicModKnowledge] stored in `public_mod_identity`.
 *
 * @property identities Identity repository.
 */
@Service
class StoredPublicModKnowledge(private val identities: PublicModIdentityRepository) : PublicModKnowledge {
    override fun verified(hashes: List<String>): Map<String, Artifact> =
        if (hashes.isEmpty()) {
            emptyMap()
        } else {
            identities.findBySha512In(hashes).sortedBy { it.verifiedAt }.associate { it.sha512 to wire.decodeFromString<Artifact>(it.artifact) }
        }

    override fun verifiedHashes(hashes: List<String>): Set<String> = if (hashes.isEmpty()) emptySet() else identities.recorded(hashes).toSet()

    override fun classifications(projects: Set<String>): Map<String, Set<Classification>> =
        if (projects.isEmpty()) {
            emptyMap()
        } else {
            identities.findByProjectIdIn(projects).groupBy({ it.projectId }, { Classification.valueOf(it.classification) }).mapValues { it.value.toSet() }
        }

    override fun record(manifest: Manifest) = store(manifest.serverId, manifest.artifacts)

    override fun recordVerified(serverId: String, artifacts: List<Artifact>) = store(serverId, artifacts.filter { it.classification != Classification.UNKNOWN })

    private fun store(serverId: String, artifacts: List<Artifact>) {
        val identified = artifacts.filter { it.provider != ModProvider.UNKNOWN }
        if (identified.isEmpty()) return
        val existing = identities.findByServerIdAndSha512In(serverId, identified.map { it.sha512 }).associateBy { it.sha512 }
        identities.saveAllAndFlush(
            identified.map { artifact ->
                (existing[artifact.sha512] ?: PublicModIdentity(artifact.sha512, serverId)).also {
                    it.projectId = artifact.projectId
                    it.versionId = artifact.versionId
                    it.classification = artifact.classification.name
                    it.provenance = artifact.evidence.joinToString("; ") { evidence -> evidence.detail }.take(1000)
                    it.artifact = wire.encodeToString(artifact.copy(classification = Classification.UNKNOWN, evidence = emptyList(), mods = emptyList()))
                    it.verifiedAt = Instant.now()
                }
            }
        )
    }
}
