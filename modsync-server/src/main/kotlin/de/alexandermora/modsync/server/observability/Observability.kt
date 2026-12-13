package de.alexandermora.modsync.server.observability

import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.server.agent.ScannerAgentRepository
import de.alexandermora.modsync.server.auth.ClientDeviceRepository
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.inventory.MinecraftServerRepository
import de.alexandermora.modsync.server.usercreated.UserCreatedRepository
import io.micrometer.core.instrument.FunctionCounter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicLong

/**
 * Publishes inventory health gauges refreshed once a minute, and the provider client counters.
 *
 * Metrics are counts and ages only and contain no identifiers.
 *
 * @property agentRepository Source of the registered agent count.
 * @property deviceRepository Source of the registered device count.
 * @property serverRepository Source of the inventory freshness figures.
 * @property userCreatedRepository Source of the registered user-created mod count.
 * @param registry Meter registry that receives the meters.
 * @param modrinth Client whose requests, failures and cache use are published.
 * @param curseForge CurseForge integration, whose counters are published when it is enabled.
 */
@Component
class Observability(
    private val agentRepository: ScannerAgentRepository,
    private val deviceRepository: ClientDeviceRepository,
    private val serverRepository: MinecraftServerRepository,
    private val userCreatedRepository: UserCreatedRepository,
    registry: MeterRegistry,
    modrinth: Modrinth,
    curseForge: CurseForgeProvider
) {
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
        agents.set(agentRepository.countByRevokedFalse())
        devices.set(deviceRepository.countByRevokedFalse())
        stale.set(serverRepository.countStale())
        age.set(serverRepository.oldestInventoryAgeSeconds() ?: 0)
        userCreated.set(userCreatedRepository.countByEnabledTrue())
    }
}
