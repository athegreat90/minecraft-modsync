package de.alexandermora.modsync.server

import de.alexandermora.modsync.curseforge.CurseForge
import de.alexandermora.modsync.curseforge.CurseForgeStatus
import de.alexandermora.modsync.curseforge.CurseForgeUnavailable
import de.alexandermora.modsync.domain.Artifact
import de.alexandermora.modsync.domain.Classification
import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.UpdateStatus
import de.alexandermora.modsync.modrinth.Modrinth
import de.alexandermora.modsync.modrinth.ModrinthUnavailable
import de.alexandermora.modsync.protocol.ProviderHttpError
import de.alexandermora.modsync.protocol.ProviderRateLimited
import de.alexandermora.modsync.server.config.CurseForgeProvider
import de.alexandermora.modsync.server.modupdate.ModUpdateDiscovery
import de.alexandermora.modsync.server.modupdate.UpdateTarget
import de.alexandermora.modsync.server.publication.AMBIGUOUS
import de.alexandermora.modsync.server.publication.NO_FINGERPRINT
import de.alexandermora.modsync.server.publication.Resolution
import de.alexandermora.modsync.server.usercreated.UserCreatedMatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Verifies what an update check reports for each kind of installed file. */
class ModUpdateDiscoveryTest {
    private val modrinth = Mockito.mock(Modrinth::class.java)
    private val curseForge = Mockito.mock(CurseForge::class.java)
    private val knowledge = FakeKnowledge()
    private val own = mutableMapOf<String, UserCreatedMatch>()
    private val resolutions = mutableMapOf<String, Resolution>()
    private val asked = mutableListOf<String>()
    private var provider = CurseForgeProvider(curseForge)
    private val target = UpdateTarget("1.21.1", "neoforge")

    private fun hash(letter: Char) = letter.toString().repeat(128)

    private fun entry(
        letter: Char,
        vararg modIds: String
    ) = ModEntry("$letter.jar", hash(letter), 10, modIds.toList())

    private fun artifact(
        project: String,
        version: String,
        pageUrl: String? = null
    ) = Artifact(project, version, "x.jar", hash('f'), 10, null, setOf("1.21.1"), setOf("neoforge"), Classification.UNKNOWN, pageUrl = pageUrl)

    private fun discover(vararg entries: ModEntry) =
        ModUpdateDiscovery(modrinth, provider, { _, _ -> own }, knowledge) { files ->
            asked += files.map { it.sha512 }
            files.associate { it.sha512 to (resolutions[it.sha512] ?: Resolution.NotFound) }
        }.discover("srv", target, entries.toList(), false)

    private fun version(
        id: String,
        number: String,
        day: Int,
        type: String = "release",
        dependencies: String = "[]"
    ): JsonObject =
        Json
            .parseToJsonElement(
                """{"id":"$id","version_number":"$number","version_type":"$type","date_published":"2026-01-${day}T00:00:00Z",
                "changelog":"notes","dependencies":$dependencies,
                "files":[{"primary":true,"filename":"$id.jar","size":20,"url":"https://cdn.modrinth.com/data/p/$id.jar","hashes":{"sha512":"${hash('c')}"}}]}"""
            ).jsonObject

    private fun lists(
        project: String,
        vararg versions: JsonObject
    ) {
        Mockito.`when`(modrinth.compatibleVersions(project, "1.21.1", "neoforge", false)).thenReturn(versions.toList())
    }

    @Test
    fun `a newer Modrinth release is offered with its download`() {
        resolutions[hash('a')] = Resolution.Identified(artifact("proj", "v1"))
        lists("proj", version("v1", "1.0.0", 10), version("v2", "1.1.0", 11))

        val result = discover(entry('a', "alpha")).single()

        assertEquals(UpdateStatus.UPDATE_AVAILABLE, result.status)
        assertEquals("alpha", result.name)
        assertEquals("MODRINTH", result.provider)
        assertEquals("1.0.0", result.installedVersion)
        assertEquals("v2.jar", result.stable?.fileName)
        assertEquals(hash('c'), result.stable?.sha512)
        assertEquals("https://modrinth.com/mod/proj/version/v2", result.stable?.pageUrl)
    }

    @Test
    fun `an installed file outside the compatible list is read on its own`() {
        resolutions[hash('a')] = Resolution.Identified(artifact("proj", "old"))
        lists("proj", version("v2", "1.1.0", 11))
        Mockito.`when`(modrinth.version("old")).thenReturn(version("old", "1.0.0", 10))

        assertEquals(UpdateStatus.UPDATE_AVAILABLE, discover(entry('a')).single().status)
    }

    @Test
    fun `verified files are not resolved again and own files are never sent anywhere`() {
        knowledge.identities[hash('a')] = artifact("proj", "v1")
        own[hash('b')] = UserCreatedMatch(1, null, null)
        lists("proj", version("v1", "1.0.0", 10))

        val results = discover(entry('a'), entry('b', "mine"), entry('d'))

        assertEquals(listOf(UpdateStatus.UP_TO_DATE, UpdateStatus.USER_CREATED_EXCLUDED, UpdateStatus.PROVIDER_NOT_FOUND), results.map { it.status })
        assertEquals(listOf(hash('d')), asked)
    }

    @Test
    fun `unidentified files say why`() {
        resolutions[hash('a')] = Resolution.Unverified(NO_FINGERPRINT)
        resolutions[hash('b')] = Resolution.Unverified(AMBIGUOUS)
        resolutions[hash('d')] = Resolution.Unverified("something else")
        resolutions[hash('e')] = Resolution.TemporarilyUnavailable

        val results = discover(entry('a'), entry('b'), entry('d'), entry('e'))

        assertEquals(
            listOf(UpdateStatus.AGENT_UNSUPPORTED, UpdateStatus.MANUAL_REVIEW_REQUIRED, UpdateStatus.PROVIDER_NOT_FOUND, UpdateStatus.PROVIDER_UNAVAILABLE),
            results.map { it.status }
        )
    }

    @Test
    fun `an outage is reported for every file of that provider and asked about once`() {
        resolutions[hash('a')] = Resolution.Identified(artifact("one", "v1"))
        resolutions[hash('b')] = Resolution.Identified(artifact("two", "v1"))
        Mockito.`when`(modrinth.compatibleVersions("one", "1.21.1", "neoforge", false)).thenThrow(ModrinthUnavailable("down"))

        val results = discover(entry('a'), entry('b'))

        assertEquals(List(2) { UpdateStatus.PROVIDER_UNAVAILABLE }, results.map { it.status })
        Mockito.verify(modrinth, Mockito.never()).compatibleVersions("two", "1.21.1", "neoforge", false)
    }

    @Test
    fun `rate limits, unknown projects and broken answers are told apart`() {
        listOf(
            ModrinthUnavailable("slow down", ProviderRateLimited("429")) to UpdateStatus.PROVIDER_RATE_LIMITED,
            ProviderHttpError(404, "gone") to UpdateStatus.PROVIDER_NOT_FOUND,
            ProviderHttpError(400, "bad") to UpdateStatus.ERROR,
            IllegalStateException("broken") to UpdateStatus.ERROR
        ).forEachIndexed { index, (failure, expected) ->
            val project = "p$index"
            resolutions[hash('a')] = Resolution.Identified(artifact(project, "v1"))
            Mockito.`when`(modrinth.compatibleVersions(project, "1.21.1", "neoforge", false)).thenThrow(failure)

            assertEquals(expected, discover(entry('a')).single().status, failure.message)
        }
    }

    @Test
    fun `dependencies of the offered release are checked against what is installed`() {
        resolutions[hash('a')] = Resolution.Identified(artifact("proj", "v1"))
        resolutions[hash('b')] = Resolution.Identified(artifact("rival", "r1"))
        lists(
            "proj",
            version("v1", "1.0.0", 10),
            version("v2", "1.1.0", 11, dependencies = """[{"project_id":"rival","dependency_type":"incompatible"},{"project_id":"library","dependency_type":"required"}]""")
        )
        lists("rival", version("r1", "1.0.0", 10))

        val result = discover(entry('a'), entry('b')).first()

        assertEquals(UpdateStatus.DEPENDENCY_CONFLICT, result.status)
        assertEquals(listOf("Incompatible with installed project rival", "Also requires project library"), result.warnings)
    }

    @Test
    fun `two files with one mod id are never offered an automatic update`() {
        resolutions[hash('a')] = Resolution.Identified(artifact("proj", "v1"))
        lists("proj", version("v1", "1.0.0", 10), version("v2", "1.1.0", 11))

        val result = discover(entry('a', "twice"), entry('b', "twice")).first()

        assertEquals(UpdateStatus.MANUAL_REVIEW_REQUIRED, result.status)
        assertTrue(result.warnings.single().contains("twice"))
    }

    private fun file(
        id: Long,
        day: Int,
        extra: String = ""
    ): JsonObject =
        Json
            .parseToJsonElement(
                """{"id":$id,"displayName":"Mod $id","fileName":"mod-$id.jar","fileLength":30,"releaseType":1,"fileDate":"2026-01-${day}T00:00:00Z"$extra}"""
            ).jsonObject

    @Test
    fun `a newer CurseForge file has to be downloaded by hand`() {
        resolutions[hash('a')] = Resolution.Identified(artifact("curseforge:7", "curseforge:1", "https://www.curseforge.com/minecraft/mc-mods/m/files/1"))
        Mockito.`when`(curseForge.compatibleFiles(7, "1.21.1", "neoforge", false)).thenReturn(
            listOf(file(1, 10), file(2, 11, ""","dependencies":[{"modId":9,"relationType":3}]"""), file(3, 12, ""","fileStatus":6"""))
        )
        Mockito.`when`(curseForge.changelog(7, 2)).thenReturn("fixed")

        val result = discover(entry('a')).single()

        assertEquals(UpdateStatus.MANUAL_DOWNLOAD_REQUIRED, result.status)
        assertEquals("curseforge:2", result.stable?.versionId, "a file CurseForge flags as malware is never offered")
        assertNull(result.stable?.url)
        assertEquals("fixed", result.stable?.changelog)
        assertEquals("https://www.curseforge.com/minecraft/mc-mods/m/files/2", result.stable?.pageUrl)
        assertEquals(listOf("Also requires project curseforge:9"), result.warnings)
    }

    @Test
    fun `CurseForge without the installed file, switched off or refusing the key`() {
        resolutions[hash('a')] = Resolution.Identified(artifact("curseforge:7", "curseforge:1"))
        Mockito.`when`(curseForge.compatibleFiles(7, "1.21.1", "neoforge", false)).thenReturn(listOf(file(2, 11)))
        assertEquals(UpdateStatus.MANUAL_REVIEW_REQUIRED, discover(entry('a')).single().status)

        Mockito.`when`(curseForge.compatibleFiles(7, "1.21.1", "neoforge", false)).thenThrow(CurseForgeUnavailable("refused"))
        Mockito.`when`(curseForge.status).thenReturn(CurseForgeStatus.UNAUTHORIZED)
        assertEquals(UpdateStatus.PROVIDER_UNAUTHORIZED, discover(entry('a')).single().status)

        Mockito.`when`(curseForge.status).thenReturn(CurseForgeStatus.RATE_LIMITED)
        assertEquals(UpdateStatus.PROVIDER_RATE_LIMITED, discover(entry('a')).single().status)

        provider = CurseForgeProvider(null)
        assertEquals(UpdateStatus.PROVIDER_DISABLED, discover(entry('a')).single().status)
    }

    @Test
    fun `a required dependency is added from its newest stable Modrinth release only`() {
        lists("library", version("v1", "1.0.0", 10), version("v2", "1.1.0", 11), version("v3", "2.0.0", 12, "beta"))
        lists("unreleased", version("v1", "1.0.0", 10, "alpha"))
        Mockito.`when`(modrinth.compatibleVersions("down", "1.21.1", "neoforge", false)).thenThrow(ModrinthUnavailable("down"))
        val discovery = ModUpdateDiscovery(modrinth, provider, { _, _ -> own }, knowledge) { emptyMap() }

        assertEquals("v2", discovery.newestStable("library", target)?.versionId)
        assertNull(discovery.newestStable("unreleased", target))
        assertNull(discovery.newestStable("down", target))
        assertNull(discovery.newestStable("curseforge:7", target))
    }
}
