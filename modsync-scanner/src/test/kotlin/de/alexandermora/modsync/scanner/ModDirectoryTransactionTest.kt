package de.alexandermora.modsync.scanner

import de.alexandermora.modsync.domain.sha512
import de.alexandermora.modsync.fixtures.FakeHttpClient
import de.alexandermora.modsync.fixtures.Fixtures
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** The shared file operations behind client installs and server updates. */
class ModDirectoryTransactionTest {
    @TempDir lateinit var root: Path

    private val mods by lazy { Files.createDirectories(root.resolve("mods")) }
    private val staged by lazy { Files.createDirectories(root.resolve("staged")) }
    private val backups by lazy { Files.createDirectories(root.resolve("backup")) }
    private val transaction by lazy { ModDirectoryTransaction(mods, staged, backups) }

    private fun hash(text: String) = sha512(text.toByteArray())

    private fun write(
        directory: Path,
        name: String,
        text: String
    ) = Files.writeString(directory.resolve(name), text)

    /** One replaced file, one renamed one (removed and added) and an untouched neighbour. */
    private fun batch(): List<FileChange> {
        write(mods, "same.jar", "v1")
        write(mods, "old-name.jar", "o1")
        write(mods, "mine.jar", "mine")
        write(staged, "same.jar", "v2")
        write(staged, "new-name.jar", "o2")
        return listOf(
            FileChange("same.jar", hash("v1"), hash("v2")),
            FileChange("old-name.jar", hash("o1"), null),
            FileChange("new-name.jar", null, hash("o2"))
        )
    }

    private fun contents() = Files.list(mods).use { files -> files.toList().associate { it.fileName.toString() to Files.readString(it) } }

    @Test
    fun `a batch is applied and restored exactly`() {
        val changes = batch()
        val before = contents()

        transaction.backUp(changes)
        transaction.apply(changes)
        assertEquals(mapOf("same.jar" to "v2", "new-name.jar" to "o2", "mine.jar" to "mine"), contents())

        transaction.restore(changes)
        assertEquals(before, contents())
    }

    @Test
    fun `a batch that stopped halfway is restored`() {
        val changes = batch()
        transaction.backUp(changes)
        transaction.apply(changes.take(2))

        transaction.restore(changes)

        assertEquals(mapOf("same.jar" to "v1", "old-name.jar" to "o1", "mine.jar" to "mine"), contents())
    }

    @Test
    fun `a file that appeared under the new name is never overwritten`() {
        val changes = batch()
        transaction.backUp(changes)
        write(mods, "new-name.jar", "somebody else")

        assertFailsWith<IllegalArgumentException> { transaction.apply(changes) }
        assertEquals("somebody else", contents().getValue("new-name.jar"))
    }

    @Test
    fun `restore changes nothing when a file was edited afterwards or a backup is damaged`() {
        val changes = batch()
        transaction.backUp(changes)
        transaction.apply(changes)
        write(mods, "same.jar", "edited")
        val edited = contents()
        assertFailsWith<IllegalArgumentException> { transaction.restore(changes) }
        assertEquals(edited, contents())

        write(mods, "same.jar", "v2")
        write(backups, "old-name.jar", "damaged")
        assertFailsWith<IllegalArgumentException> { transaction.restore(changes) }
        assertEquals("v2", contents().getValue("same.jar"))
    }

    @Test
    fun `unsafe names are refused`() {
        assertFailsWith<IllegalArgumentException> { transaction.apply(listOf(FileChange("../escape.jar", null, hash("x")))) }
    }

    @Test
    fun `a download is kept only when it is the expected archive`() {
        val bytes = Files.readAllBytes(Fixtures.jar(root.resolve("source.jar"), "mod"))
        val url = "https://cdn.modrinth.com/data/p/mod.jar"
        val client = FakeHttpClient(200, bytes)
        val expected = ExpectedDownload(url, bytes.size.toLong(), sha512(bytes))

        downloadMod(client, expected, staged.resolve("mod.jar"))
        assertContentEquals(bytes, Files.readAllBytes(staged.resolve("mod.jar")))

        listOf(
            expected.copy(sha512 = hash("other")),
            expected.copy(size = bytes.size + 1L),
            expected.copy(size = bytes.size - 1L)
        ).forEachIndexed { index, wrong ->
            assertFailsWith<IllegalArgumentException> { downloadMod(client, wrong, staged.resolve("wrong-$index.jar")) }
        }
        assertFailsWith<IllegalArgumentException> { downloadMod(FakeHttpClient(404, bytes), expected, staged.resolve("gone.jar")) }
    }

    @Test
    fun `only the official CDN is contacted`() {
        val client = FakeHttpClient(200, ByteArray(1))
        listOf(
            "http://cdn.modrinth.com/data/p/mod.jar",
            "https://example.com/data/p/mod.jar",
            "https://user@cdn.modrinth.com/data/p/mod.jar",
            "https://cdn.modrinth.com:8443/data/p/mod.jar",
            "https://cdn.modrinth.com/other/mod.jar"
        ).forEach { url ->
            assertFailsWith<IllegalArgumentException> { downloadMod(client, ExpectedDownload(url, 1, hash("x")), staged.resolve("no.jar")) }
        }
        assertFailsWith<IllegalStateException> { downloadMod(client, ExpectedDownload(null, 1, hash("x")), staged.resolve("no.jar")) }
        assertEquals(0, client.requests.size)
        assertFalse(Files.exists(staged.resolve("no.jar")))
    }
}
