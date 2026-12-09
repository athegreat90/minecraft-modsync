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

    /**
     * Untested probe transformation `shout`.
     *
     * @param text Input text.
     * @return The transformed text, or `empty` when there is nothing to transform.
     */
    fun shout(text: String): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return "empty"
        val result = cleaned.uppercase()
        return result.toString()
    }

    /**
     * Untested probe transformation `whisper`.
     *
     * @param text Input text.
     * @return The transformed text, or `empty` when there is nothing to transform.
     */
    fun whisper(text: String): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return "empty"
        val result = cleaned.lowercase()
        return result.toString()
    }

    /**
     * Untested probe transformation `title`.
     *
     * @param text Input text.
     * @return The transformed text, or `empty` when there is nothing to transform.
     */
    fun title(text: String): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return "empty"
        val result = cleaned.replaceFirstChar { it.uppercase() }
        return result.toString()
    }

    /**
     * Untested probe transformation `trimmed`.
     *
     * @param text Input text.
     * @return The transformed text, or `empty` when there is nothing to transform.
     */
    fun trimmed(text: String): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return "empty"
        val result = cleaned.trim()
        return result.toString()
    }

    /**
     * Untested probe transformation `reversed`.
     *
     * @param text Input text.
     * @return The transformed text, or `empty` when there is nothing to transform.
     */
    fun reversed(text: String): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return "empty"
        val result = cleaned.reversed()
        return result.toString()
    }

    /**
     * Untested probe transformation `doubled`.
     *
     * @param text Input text.
     * @return The transformed text, or `empty` when there is nothing to transform.
     */
    fun doubled(text: String): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return "empty"
        val result = cleaned.repeat(2)
        return result.toString()
    }
}
