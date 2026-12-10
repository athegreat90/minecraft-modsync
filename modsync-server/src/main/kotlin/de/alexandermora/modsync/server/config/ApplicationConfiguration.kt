package de.alexandermora.modsync.server.config

import de.alexandermora.modsync.curseforge.CurseForge
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.protocol.wire
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.Json
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder

/**
 * The optional CurseForge integration.
 *
 * @property client Null while CurseForge is disabled or has no usable key; everything else works without it.
 */
class CurseForgeProvider(val client: CurseForge?)

private val logger = KotlinLogging.logger {}

/** Declares the shared infrastructure beans: wire-format JSON, provider clients and password encoder. */
@Configuration
class ApplicationConfiguration {
    /**
     * Provides CurseForge when it is switched on and has a key. A missing or malformed key only logs a warning, so a
     * configuration mistake never stops the server.
     *
     * @param enabled Whether the administrator switched CurseForge on.
     * @param apiKey CurseForge API key; it stays inside the client.
     * @return The integration, without a client when it cannot be used.
     */
    @Bean
    fun curseForge(
        @Value($$"${modsync.curseforge.enabled:false}") enabled: Boolean,
        @Value($$"${modsync.curseforge.api-key:}") apiKey: String
    ): CurseForgeProvider {
        if (!enabled) return CurseForgeProvider(null)
        val client = runCatching { CurseForge(apiKey.trim()) }.getOrNull()
        if (client == null) logger.warn { "CurseForge is enabled but has no usable API key, so it stays disabled" }
        return CurseForgeProvider(client)
    }

    /**
     * Provides the shared wire format; the kotlinx message converter uses it so HTTP bodies match the client protocol.
     *
     * @return The protocol [Json] instance.
     */
    @Bean fun json(): Json = wire

    /**
     * Provides the bounded, rate-limited Modrinth API client used for hash identification and update lookups.
     *
     * @return A new client with default limits.
     */
    @Bean fun modrinth() = Modrinth()

    /**
     * Provides the Argon2id encoder that hashes user passwords.
     *
     * @return Encoder using the Spring Security 5.8 default parameters.
     */
    @Bean fun passwords() = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()
}
