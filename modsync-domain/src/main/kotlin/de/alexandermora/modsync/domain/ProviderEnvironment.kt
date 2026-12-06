package de.alexandermora.modsync.domain

/** What a provider declares about one side (client or server) of a project. */
enum class SideSupport {
    REQUIRED,
    OPTIONAL,
    UNSUPPORTED,
    UNKNOWN;

    /** Companion with the parser of the provider's wording. */
    companion object {
        /**
         * Reads the provider's wording, so a value this code does not know is [UNKNOWN] instead of an error.
         *
         * @param value Provider value such as `required`, or null.
         * @return The matching support.
         */
        fun parse(value: String?): SideSupport = entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: UNKNOWN
    }
}

/**
 * Where a project runs, as its provider declares it for the project as a whole (not for one version).
 *
 * @property client Support on the client.
 * @property server Support on the server.
 */
data class ProviderEnvironment(val client: SideSupport, val server: SideSupport) {
    /**
     * The classification this declaration implies, or null when it implies none (an unknown side, or a project
     * that supports neither side).
     *
     * @return The classification, or null.
     */
    fun classification(): Classification? =
        when {
            client == SideSupport.UNKNOWN || server == SideSupport.UNKNOWN -> null
            client == SideSupport.UNSUPPORTED && server == SideSupport.UNSUPPORTED -> null
            client == SideSupport.UNSUPPORTED -> Classification.SERVER_ONLY
            client == SideSupport.REQUIRED && server == SideSupport.REQUIRED -> Classification.BOTH_REQUIRED
            client == SideSupport.REQUIRED -> Classification.CLIENT_REQUIRED
            else -> Classification.CLIENT_OPTIONAL
        }
}
