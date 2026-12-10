package de.alexandermora.modsync.server.observability

import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.server.config.CurseForgeProvider
import io.micrometer.core.instrument.FunctionCounter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicLong

/**
 * Publishes inventory health gauges refreshed once a minute, and the provider client counters.
 *
 * Metrics are counts and ages only and contain no identifiers.
 *
 * @property db JDBC access for the count queries.
 * @param registry Meter registry that receives the meters.
 * @param modrinth Client whose requests, failures and cache use are published.
 * @param curseForge CurseForge integration, whose counters are published when it is enabled.
 */
@Component
class Observability(private val db: JdbcTemplate, registry: MeterRegistry, modrinth: Modrinth, curseForge: CurseForgeProvider) {
    private val agents = AtomicLong()
    private val devices = AtomicLong()
    private val stale = AtomicLong()
    private val age = AtomicLong()
    private val userCreated = AtomicLong()

    init {
        registry.gauge("modsync.agents.registered", agents)
        registry.gauge("modsync.devices.registered", devices)
        registry.gauge("modsync.inventory.stale", stale)
        registry.gauge("modsync.inventory.oldest.age.seconds", age)
        registry.gauge("modsync.usercreated.registered", userCreated)
        FunctionCounter.builder("modsync.modrinth.requests", modrinth) { it.stats().requests.toDouble() }.register(registry)
        FunctionCounter.builder("modsync.modrinth.failures", modrinth) { it.stats().failures.toDouble() }.register(registry)
        FunctionCounter.builder("modsync.modrinth.cache", modrinth) { it.stats().cacheHits.toDouble() }.tag("result", "hit").register(registry)
        FunctionCounter.builder("modsync.modrinth.cache", modrinth) { it.stats().cacheMisses.toDouble() }.tag("result", "miss").register(registry)
        curseForge.client?.let { client ->
            FunctionCounter.builder("modsync.curseforge.requests", client) { it.stats().requests.toDouble() }.register(registry)
            FunctionCounter.builder("modsync.curseforge.failures", client) { it.stats().failures.toDouble() }.register(registry)
            FunctionCounter.builder("modsync.curseforge.cache", client) { it.stats().cacheHits.toDouble() }.tag("result", "hit").register(registry)
            FunctionCounter.builder("modsync.curseforge.cache", client) { it.stats().cacheMisses.toDouble() }.tag("result", "miss").register(registry)
        }
    }

    /** Recomputes the gauge values from the database. */
    @Scheduled(fixedDelay = 60000)
    fun refresh() {
        agents.set(count("SELECT COUNT(*) FROM scanner_agents WHERE revoked=FALSE"))
        devices.set(count("SELECT COUNT(*) FROM client_devices WHERE revoked=FALSE"))
        stale.set(count("SELECT COUNT(*) FROM minecraft_servers WHERE inventory_at IS NULL OR inventory_at < CURRENT_TIMESTAMP - INTERVAL 15 MINUTE"))
        age.set(count("SELECT COALESCE(MAX(TIMESTAMPDIFF(SECOND,inventory_at,CURRENT_TIMESTAMP)),0) FROM minecraft_servers"))
        userCreated.set(count("SELECT COUNT(*) FROM user_created_mods WHERE enabled=TRUE"))
    }

    /**
     * Runs a single-value count query.
     *
     * @param sql Query returning one number.
     * @return The value, or 0 when the query returns null.
     */
    private fun count(sql: String): Long = db.queryForObject(sql, Long::class.java) ?: 0
}
