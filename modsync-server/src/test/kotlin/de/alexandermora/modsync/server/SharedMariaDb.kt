package de.alexandermora.modsync.server

import org.testcontainers.mariadb.MariaDBContainer
import java.sql.DriverManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Single JVM-scoped MariaDB 11.4 container shared across integration test classes.
 *
 * Each test class receives an isolated schema so every suite keeps a clean database while starting the container once per worker JVM.
 */
object SharedMariaDb {
    /** Connection details of an isolated database inside the shared container. */
    data class IsolatedDb(val jdbcUrl: String, val username: String, val password: String)

    private val sequence = AtomicInteger(0)
    private val perClass = ConcurrentHashMap<Class<*>, IsolatedDb>()

    private val container: MariaDBContainer by lazy {
        MariaDBContainer("mariadb:11.4.14")
            .withUsername("modsync")
            .withPassword("test")
            .apply {
                start()
                DriverManager.getConnection(jdbcUrl, "root", password).use { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute("SET GLOBAL max_connections = 300")
                    }
                }
            }
    }

    /**
     * Whether [jdbcUrl] is the URL of a database this object created in its own container during this run.
     *
     * @param jdbcUrl URL to check.
     * @return True only for a URL [forClass] returned.
     */
    fun issued(jdbcUrl: String): Boolean = perClass.values.any { it.jdbcUrl == jdbcUrl }

    /** The host name the container's MariaDB reports as `@@hostname` (the container id), to recognise the server behind a URL. */
    val serverHostname: String get() = checkNotNull(container.containerInfo.config.hostName) { "the test container reports no host name" }

    /** Returns an isolated database dedicated to [owner]. */
    fun forClass(owner: Class<*>): IsolatedDb =
        perClass.computeIfAbsent(owner) {
            val prefix =
                owner.simpleName
                    .lowercase()
                    .filter { it in 'a'..'z' || it in '0'..'9' }
                    .take(24)
            val name = "test_${prefix}_${sequence.incrementAndGet()}"
            DriverManager.getConnection(container.jdbcUrl, "root", container.password).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("CREATE DATABASE `$name`")
                    statement.execute("GRANT ALL PRIVILEGES ON `$name`.* TO '${container.username}'@'%'")
                }
            }
            IsolatedDb(
                jdbcUrl = "jdbc:mariadb://${container.host}:${container.firstMappedPort}/$name",
                username = container.username,
                password = container.password
            )
        }
}
