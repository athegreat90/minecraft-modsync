package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.server.knowledge.PublicModKnowledge

/** In-memory knowledge base for tests. */
class FakeKnowledge : PublicModKnowledge {
    val identities = mutableMapOf<String, Artifact>()
    val projects = mutableMapOf<String, Set<Classification>>()
    val recorded = mutableListOf<Manifest>()
    var classificationsFailure: RuntimeException? = null

    override fun verified(hashes: List<String>) = identities.filterKeys { it in hashes }

    override fun verifiedHashes(hashes: List<String>) = verified(hashes).keys

    override fun classifications(projects: Set<String>): Map<String, Set<Classification>> {
        classificationsFailure?.let { throw it }
        return this.projects.filterKeys { it in projects }
    }

    override fun record(manifest: Manifest) {
        recorded += manifest
    }
}
