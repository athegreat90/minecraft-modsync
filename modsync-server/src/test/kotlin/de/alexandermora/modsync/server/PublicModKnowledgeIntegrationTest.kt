package de.alexandermora.modsync.server

import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.Evidence
import de.alexandermora.modsync.domain.Manifest
import de.alexandermora.modsync.server.knowledge.PublicModIdentityRepository
import de.alexandermora.modsync.server.knowledge.StoredPublicModKnowledge
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.orm.jpa.JpaTransactionManager
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Verifies what publications teach the public mod knowledge base, against MariaDB. */
class PublicModKnowledgeIntegrationTest {
    private val database = SharedMariaDb.forClass(PublicModKnowledgeIntegrationTest::class.java)

    private lateinit var db: JdbcTemplate
    private lateinit var knowledge: StoredPublicModKnowledge
    private lateinit var tx: TransactionTemplate

    @BeforeEach fun prepare() {
        val source = DriverManagerDataSource(database.jdbcUrl, database.username, database.password)
        Flyway
            .configure()
            .dataSource(source)
            .load()
            .migrate()
        val emf =
            LocalContainerEntityManagerFactoryBean().apply {
                dataSource = source
                setPackagesToScan("de.alexandermora.modsync.server")
                jpaVendorAdapter = HibernateJpaVendorAdapter()
                setJpaPropertyMap(mapOf("hibernate.type.preferred_instant_jdbc_type" to "TIMESTAMP", "hibernate.hbm2ddl.auto" to "validate"))
                afterPropertiesSet()
            }
        val factory = JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(emf.`object`!!))
        db = JdbcTemplate(source)
        db.update("DELETE FROM public_mod_identity")
        knowledge = StoredPublicModKnowledge(factory.getRepository(PublicModIdentityRepository::class.java))
        tx = TransactionTemplate(JpaTransactionManager(emf.`object`!!))
    }

    private fun server(): String {
        val id = UUID.randomUUID().toString()
        db.update("INSERT INTO minecraft_servers (id, name, minecraft_version, loader) VALUES (?,?,?,?)", id, "s", "1.21.1", "neoforge")
        return id
    }

    private fun artifact(
        project: String,
        hash: String,
        classification: Classification,
        url: String? = "https://cdn.modrinth.com/data/$project/x.jar"
    ) = Artifact(project, "v1", "$project.jar", hash, 1, url, setOf("1.21.1"), setOf("neoforge"), classification, evidence = listOf(Evidence("administrator", "Checked")))

    private fun publish(
        server: String,
        vararg artifacts: Artifact
    ) = tx.execute { knowledge.record(Manifest(server, 1, "1.21.1", "neoforge", null, artifacts.toList(), "2026-01-01T00:00:00Z", "d")) }

    /** Only downloadable artifacts are identities; what is returned carries no server's judgement. */
    @Test fun recordsDownloadableArtifactsOnly() {
        val public = "a".repeat(128)
        val manual = "b".repeat(128)
        publish(server(), artifact("p", public, Classification.BOTH_REQUIRED), artifact("user-created:1", manual, Classification.SERVER_ONLY, null))

        val verified = knowledge.verified(listOf(public, manual))

        assertEquals(setOf(public), verified.keys)
        assertEquals(Classification.UNKNOWN, verified.getValue(public).classification)
        assertTrue(verified.getValue(public).evidence.isEmpty())
        assertEquals("Checked", db.queryForObject("SELECT provenance FROM public_mod_identity", String::class.java))
    }

    /** A verified CurseForge file is an identity although it has no download URL. */
    @Test fun recordsCurseForgeArtifacts() {
        val hash = "e".repeat(128)
        publish(server(), artifact("curseforge:7", hash, Classification.BOTH_REQUIRED, null))

        assertEquals("curseforge:7", knowledge.verified(listOf(hash)).getValue(hash).projectId)
    }

    /** Each server keeps one record per hash, and a project collects every recorded classification. */
    @Test fun classificationsAreCollectedAcrossServers() {
        val hash = "c".repeat(128)
        val first = server()
        publish(first, artifact("q", hash, Classification.CLIENT_OPTIONAL))
        publish(first, artifact("q", hash, Classification.CLIENT_REQUIRED))
        publish(server(), artifact("q", "d".repeat(128), Classification.SERVER_ONLY))

        assertEquals(mapOf("q" to setOf(Classification.CLIENT_REQUIRED, Classification.SERVER_ONLY)), knowledge.classifications(setOf("q", "none")))
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM public_mod_identity", Int::class.java))
    }
}
