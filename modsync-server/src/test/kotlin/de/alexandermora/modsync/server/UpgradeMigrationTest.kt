package de.alexandermora.modsync.server

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.mariadb.MariaDBContainer
import java.util.UUID
import kotlin.test.assertEquals

/** Verifies that a database created by 0.7 upgrades in place. */
@Testcontainers
class UpgradeMigrationTest {
    companion object {
        @Container @JvmField
        val database = MariaDBContainer("mariadb:11.4.14")
    }

    /** The migrations after V6 only add, so existing servers survive and the new tables start empty. */
    @Test fun aVersionSixDatabaseUpgradesInPlace() {
        val source = DriverManagerDataSource(database.jdbcUrl, database.username, database.password)
        val db = JdbcTemplate(source)
        Flyway
            .configure()
            .dataSource(source)
            .cleanDisabled(false)
            .load()
            .clean()
        Flyway
            .configure()
            .dataSource(source)
            .target("6")
            .load()
            .migrate()
        val server = UUID.randomUUID().toString()
        db.update("INSERT INTO minecraft_servers (id, name, minecraft_version, loader) VALUES (?,?,?,?)", server, "Old", "1.21.1", "neoforge")

        val flyway =
            Flyway
                .configure()
                .dataSource(source)
                .load()
        flyway.migrate()
        flyway.validate()

        assertEquals("Old", db.queryForObject("SELECT name FROM minecraft_servers WHERE id = ?", String::class.java, server))
        listOf("user_created_mods", "public_mod_identity", "project_classification").forEach {
            assertEquals(0L, db.queryForObject("SELECT COUNT(*) FROM $it", Long::class.java), it)
        }
    }

    /** V9 keeps every approval, recognises who made it, and derives each project's decision from approved files already verified. */
    @Test fun aVersionEightDatabaseBackfillsTheProjectClassification() {
        val source = DriverManagerDataSource(database.jdbcUrl, database.username, database.password)
        val db = JdbcTemplate(source)
        Flyway
            .configure()
            .dataSource(source)
            .cleanDisabled(false)
            .load()
            .clean()
        Flyway
            .configure()
            .dataSource(source)
            .target("8")
            .load()
            .migrate()
        val server = UUID.randomUUID().toString()
        db.update("INSERT INTO minecraft_servers (id, name, minecraft_version, loader) VALUES (?,?,?,?)", server, "Old", "1.21.1", "neoforge")
        val hashes = listOf("1", "2", "3").map { it.repeat(128) }
        listOf(
            Triple(hashes[0], "mine", "kotlin"),
            Triple(hashes[1], "Automatically inherited from trusted project other", "other"),
            Triple(hashes[2], "User-created registration #4", "local")
        ).forEach { (hash, reason, project) ->
            db.update("INSERT INTO classification_overrides (server_id, sha512, classification, reason) VALUES (?,?,?,?)", server, hash, "BOTH_REQUIRED", reason)
            db.update(
                "INSERT INTO public_mod_identity (sha512, server_id, project_id, version_id, classification, provenance, artifact, verified_at) VALUES (?,?,?,?,?,?,?,NOW(6))",
                hash,
                server,
                project,
                "v1",
                "BOTH_REQUIRED",
                "p",
                "{}"
            )
        }

        Flyway
            .configure()
            .dataSource(source)
            .load()
            .migrate()

        assertEquals(listOf("ADMIN", "AUTO", "USER_CREATED"), db.queryForList("SELECT source FROM classification_overrides ORDER BY sha512", String::class.java))
        assertEquals(
            mapOf("kotlin" to "ADMIN", "other" to "MANIFEST"),
            db.queryForList("SELECT project_id, origin FROM project_classification WHERE server_id = ?", server).associate { it["project_id"] as String to it["origin"] as String }
        )
    }
}
