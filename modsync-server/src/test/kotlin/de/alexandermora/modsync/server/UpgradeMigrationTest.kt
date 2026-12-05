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
        listOf("user_created_mods", "public_mod_identity").forEach {
            assertEquals(0L, db.queryForObject("SELECT COUNT(*) FROM $it", Long::class.java), it)
        }
    }
}
