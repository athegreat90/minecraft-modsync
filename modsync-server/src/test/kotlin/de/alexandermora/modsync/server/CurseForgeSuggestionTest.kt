package de.alexandermora.modsync.server

import de.alexandermora.modsync.curseforge.CurseForge
import de.alexandermora.modsync.curseforge.CurseForgeUnavailable
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.protocol.wire
import de.alexandermora.modsync.server.common.AuditService
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.inventory.InventoryService
import de.alexandermora.modsync.server.inventory.MinecraftServer
import de.alexandermora.modsync.server.suggestion.Candidate
import de.alexandermora.modsync.server.suggestion.ClaudeAdvisor
import de.alexandermora.modsync.server.suggestion.SuggestionService
import de.alexandermora.modsync.server.ui.api.UiProblem
import de.alexandermora.modsync.server.usercreated.UserCreatedService
import kotlinx.serialization.json.jsonObject
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Verifies CurseForge search results as hints for unidentified files. */
class CurseForgeSuggestionTest {
    private val hash = "a".repeat(128)
    private val inventory =
        Mockito.mock(InventoryService::class.java).also {
            Mockito.`when`(it.server("srv")).thenReturn(MinecraftServer(id = "srv", minecraftVersion = "1.21.1", loader = "neoforge", snapshotId = "scan"))
            Mockito.`when`(it.entries("scan")).thenReturn(listOf(ModEntry("mine-1.0.jar", hash, 1, modIds = listOf("mine"))))
        }
    private val curseForge = Mockito.mock(CurseForge::class.java)
    private val service =
        SuggestionService(
            inventory,
            Mockito.mock(UserCreatedService::class.java),
            FakeKnowledge(),
            Mockito.mock(Modrinth::class.java),
            ClaudeAdvisor("", "model", 1, "http://127.0.0.1:1"),
            Mockito.mock(AuditService::class.java),
            CurseForgeProvider(curseForge)
        )

    private fun hit(
        slug: String,
        page: String
    ) = wire.parseToJsonElement("""{"slug":"$slug","name":"Mine","summary":"It","links":{"websiteUrl":"$page"}}""").jsonObject

    /** Only results with a usable slug and an official page are offered, marked as CurseForge's. */
    @Test
    fun curseForgeResultsAreOfferedWithTheirOfficialPage() {
        val page = "https://www.curseforge.com/minecraft/mc-mods/mine"
        Mockito
            .`when`(curseForge.search("mine", "1.21.1", "neoforge", 5))
            .thenReturn(listOf(hit("mine", page), hit("elsewhere", "https://evil.example/mine"), hit("../bad", page)))

        val candidates = service.suggestions("srv", hash).candidates

        assertEquals(listOf(Candidate("curseforge:mine", "Mine", "It", page, true, provider = "CURSEFORGE")), candidates)
    }

    /** An empty list never stands for a search CurseForge did not answer. */
    @Test
    fun aCurseForgeOutageIsNotAnEmptyResult() {
        Mockito.`when`(curseForge.search("mine", "1.21.1", "neoforge", 5)).thenThrow(CurseForgeUnavailable("down"))

        assertEquals("CURSEFORGE_UNAVAILABLE", assertFailsWith<UiProblem> { service.suggestions("srv", hash) }.code)
    }
}
