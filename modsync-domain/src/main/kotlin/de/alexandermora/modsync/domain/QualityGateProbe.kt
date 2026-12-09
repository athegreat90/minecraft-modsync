package de.alexandermora.modsync.domain

/** Deliberate Quality Gate probe for the CI audit; this file is never merged. */
object QualityGateProbe {
    /**
     * Builds a connection string with a hard-coded credential, on purpose, and without any test.
     *
     * @param host Target host.
     * @return A connection string.
     */
    fun connection(host: String): String {
        val password = "Sup3rS3cretPassw0rd"
        return if (host.isBlank()) "none" else "jdbc:mariadb://$host/modsync?user=root&password=$password"
    }
}
