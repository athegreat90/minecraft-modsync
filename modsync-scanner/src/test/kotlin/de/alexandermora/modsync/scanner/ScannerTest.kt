package de.alexandermora.modsync.scanner

import de.alexandermora.modsync.domain.*
import de.alexandermora.modsync.fixtures.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.zip.*
import kotlin.test.*

class ScannerTest {
    @TempDir lateinit var dir: Path

    private fun jar(name: String, metadata: String): Path =
        dir.resolve(name).also { p ->
            ZipOutputStream(Files.newOutputStream(p)).use {
                it.putNextEntry(ZipEntry("META-INF/neoforge.mods.toml"))
                it.write(metadata.toByteArray())
                it.closeEntry()
            }
        }

    @Test fun `extracts ids without treating display test as sidedness`() {
        val p = jar("test.jar", "modLoader=\"javafml\"\nloaderVersion=\"[1,)\"\nlicense=\"MIT\"\n[[mods]]\nmodId=\"test\"\nversion=\"1\"\ndisplayTest=\"IGNORE_ALL_VERSION\"")
        val entry = Scanner().scan(dir).single()
        assertEquals(listOf("test"), entry.modIds)
        assertEquals(fileHash(p), entry.sha512)
        assertEquals(Classification.UNKNOWN, entry.classification)
    }

    @Test fun `malformed archive fails whole scan`() {
        Files.writeString(dir.resolve("broken.jar"), "broken")
        assertFails { Scanner().scan(dir) }
    }

    @Test fun `corrupt jar names its basename, recovery and keeps the cause`() {
        Files.writeString(dir.resolve("broken.jar"), "broken")
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertIs<IllegalArgumentException>(failure)
        assertEquals("broken.jar", failure.fileName)
        assertTrue(failure.message!!.contains("'broken.jar'"), failure.message)
        assertTrue(failure.message!!.contains("Replace it or re-download it"), failure.message)
        assertIs<ZipException>(failure.cause)
        assertFalse(failure.message!!.contains(dir.toString()), failure.message)
        assertFalse(failure.message!!.contains("ZipException"), failure.message)
        assertCode(failure, "JAR_UNREADABLE")
    }

    /** The stable code closes the prose, after the recovery action, and is exposed as a property. */
    private fun assertCode(failure: JarScanException, code: String) {
        assertTrue(failure.message!!.endsWith("then run again. [$code]"), failure.message)
        assertEquals(code, failure.code)
    }

    /** An intact end record separates a damaged archive from a cut-off one. */
    @Test fun `damaged central directory is unreadable rather than truncated`() {
        val p = jar("damaged.jar", "modLoader=\"javafml\"")
        val bytes = Files.readAllBytes(p)
        val buf =
            java.nio.ByteBuffer
                .wrap(bytes)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val central = (0..bytes.size - 4).single { buf.getInt(it) == 0x02014b50 }
        buf.putInt(central, 0)
        Files.write(p, bytes)
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertIs<ZipException>(failure.cause)
        assertCode(failure, "JAR_UNREADABLE")
    }

    @Test fun `wrapped permission failure keeps its code and cause`() {
        val cause = java.io.UncheckedIOException(java.nio.file.AccessDeniedException("/home/user/mods/a.jar"))
        val failure = JarScanException("a.jar", cause)
        assertSame(cause, failure.cause)
        assertFalse(failure.message!!.contains("/home/user"), failure.message)
        assertCode(failure, "JAR_PERMISSION_DENIED")
    }

    @Test fun `jar modified during the scan is discarded with its code`() {
        jar("moving.jar", "modLoader=\"javafml\"")
        val scanner =
            Scanner(512L * 1024 * 1024, 10000, false) {
                Files.setLastModifiedTime(it, FileTime.fromMillis(0))
                Files.newInputStream(it)
            }
        val failure = assertFailsWith<JarScanException> { scanner.scan(dir) }
        assertEquals("moving.jar", failure.fileName)
        assertCode(failure, "JAR_CHANGED_DURING_SCAN")
    }

    @Test fun `zero byte and header only jars have their own codes`() {
        val valid = Files.readAllBytes(jar("valid.jar", "modLoader=\"javafml\""))
        Files.delete(dir.resolve("valid.jar"))
        for ((bytes, code) in listOf(ByteArray(0) to "JAR_EMPTY", valid.copyOf(24) to "JAR_TRUNCATED")) {
            val path = Files.write(dir.resolve("sample.jar"), bytes)
            val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
            assertEquals("sample.jar", failure.fileName)
            assertIs<ZipException>(failure.cause)
            assertFalse(failure.message!!.contains(dir.toString()), failure.message)
            assertCode(failure, code)
            Files.delete(path)
        }
    }

    @Test fun `oversized jar names its basename, recovery and code`() {
        jar("a-good.jar", "modLoader=\"javafml\"")
        jar("big.jar", "modLoader=\"javafml\"\n# hunter2 " + "x".repeat(4000))
        val limit = Files.size(dir.resolve("a-good.jar"))
        val failure = assertFailsWith<JarScanException> { Scanner(maxJarBytes = limit).scan(dir) }
        assertEquals("big.jar", failure.fileName)
        assertTrue(failure.message!!.contains("'big.jar'"), failure.message)
        assertFalse(failure.message!!.contains("hunter2") || failure.message!!.contains(dir.toString()), failure.message)
        assertCode(failure, "JAR_TOO_LARGE")
    }

    @Test fun `unsafe jar name is sanitized and coded`() {
        org.junit.jupiter.api.Assumptions
            .assumeFalse(System.getProperty("os.name").startsWith("Windows"), "Windows cannot create this file name")
        jar("bad:\nname.jar", "modLoader=\"javafml\"")
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertEquals("bad:?name.jar", failure.fileName)
        assertTrue(failure.message!!.contains("'bad:?name.jar'"), failure.message)
        assertFalse(failure.message!!.contains('\n') || failure.message!!.contains(dir.toString()), failure.message)
        assertCode(failure, "JAR_UNSAFE_NAME")
    }

    @Test fun `truncated jar fails the whole scan even beside valid jars`() {
        val good = jar("a-good.jar", "modLoader=\"javafml\"")
        val bytes = Files.readAllBytes(good)
        Files.write(dir.resolve("b-truncated.jar"), bytes.copyOf(bytes.size / 2))
        jar("c-good.jar", "modLoader=\"javafml\"")
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertEquals("b-truncated.jar", failure.fileName)
        assertCode(failure, "JAR_TRUNCATED")
    }

    @Test fun `unreadable jar reports permission guidance deterministically`() {
        jar("locked.jar", "modLoader=\"javafml\"")
        val scanner = Scanner(512L * 1024 * 1024, 10000, false) { throw java.nio.file.AccessDeniedException(it.toString(), null, "denied") }
        val failure = assertFailsWith<JarScanException> { scanner.scan(dir) }
        assertEquals("locked.jar", failure.fileName)
        assertTrue(failure.message!!.contains("permission denied"), failure.message)
        assertTrue(failure.message!!.contains("readable"), failure.message)
        assertIs<java.nio.file.AccessDeniedException>(failure.cause)
        assertFalse(failure.message!!.contains(dir.toString()), failure.message)
        assertCode(failure, "JAR_PERMISSION_DENIED")
    }

    /** Writes a DEFLATED metadata entry whose central-directory header declares [declared] bytes instead of the real size. */
    private fun jarWithDeclaredSize(name: String, content: ByteArray, declared: Long): Path {
        val p = dir.resolve(name)
        ZipOutputStream(Files.newOutputStream(p)).use {
            it.putNextEntry(ZipEntry("META-INF/neoforge.mods.toml"))
            it.write(content)
            it.closeEntry()
        }
        val bytes = Files.readAllBytes(p)
        val buf =
            java.nio.ByteBuffer
                .wrap(bytes)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var i = 0
        while (i <= bytes.size - 4) {
            val sig = buf.getInt(i)
            if (sig == 0x02014b50) buf.putInt(i + 24, declared.toInt()) // central directory: uncompressed size
            i++
        }
        Files.write(p, bytes)
        return p
    }

    @Test fun `deflated entry with understated size is a corrupt jar`() {
        jarWithDeclaredSize("liar.jar", ByteArray(5000) { 'a'.code.toByte() }, 10)
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertEquals("liar.jar", failure.fileName)
        assertTrue(failure.message!!.contains("corrupt or not a valid archive"), failure.message)
        assertIs<ZipException>(failure.cause)
    }

    @Test fun `deflated entry with overstated size below the limit is a corrupt jar`() {
        jarWithDeclaredSize("liar2.jar", "modLoader=\"javafml\"\n".toByteArray(), 5000)
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertEquals("liar2.jar", failure.fileName)
        assertIs<ZipException>(failure.cause)
    }

    @Test fun `deflated entry with one real byte beyond the declared limit is rejected`() {
        val limit = 1048576
        val prefix = "modLoader=\"javafml\"\n#".toByteArray()
        // Valid metadata fills exactly the accepted limit; one more real byte follows while the header declares the limit.
        val content = ByteArray(limit + 1) { 'a'.code.toByte() }
        prefix.copyInto(content)
        jarWithDeclaredSize("huge.jar", content, limit.toLong())
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertEquals("huge.jar", failure.fileName)
        assertTrue(failure.message!!.contains("corrupt or not a valid archive"), failure.message)
        assertIs<ZipException>(failure.cause)
    }

    @Test fun `damaged manifest entry fails the manifest lookup as a corrupt jar`() {
        val p = dir.resolve("bad-manifest.jar")
        val manifestName = "META-INF/MANIFEST.MF"
        ZipOutputStream(Files.newOutputStream(p)).use {
            it.putNextEntry(ZipEntry("META-INF/neoforge.mods.toml"))
            it.write("[[mods]]\nmodId=\"bad\"\nversion=\"\${file.jarVersion}\"".toByteArray())
            it.closeEntry()
            it.putNextEntry(ZipEntry(manifestName))
            it.write(ByteArray(5000) { 'a'.code.toByte() })
            it.closeEntry()
        }
        // Understate the size of the manifest entry only, so the metadata entry stays readable.
        val bytes = Files.readAllBytes(p)
        val buf =
            java.nio.ByteBuffer
                .wrap(bytes)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val nameBytes = manifestName.toByteArray()
        var patched = 0
        var i = 0
        while (i <= bytes.size - 46) {
            if (buf.getInt(i) == 0x02014b50 && buf.getShort(i + 28).toInt() == nameBytes.size &&
                bytes.copyOfRange(i + 46, i + 46 + nameBytes.size).contentEquals(nameBytes)
            ) {
                buf.putInt(i + 24, 10)
                patched++
            }
            i++
        }
        assertEquals(1, patched)
        Files.write(p, bytes)
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertEquals("bad-manifest.jar", failure.fileName)
        assertTrue(failure.message!!.contains("'bad-manifest.jar'"), failure.message)
        assertTrue(failure.message!!.contains("corrupt or not a valid archive"), failure.message)
        assertTrue(failure.message!!.contains("Replace it or re-download it"), failure.message)
        assertFalse(failure.message!!.contains("malformed mod metadata"), failure.message)
        assertIs<ZipException>(failure.cause)
        assertFalse(failure.message!!.contains(dir.toString()), failure.message)
    }

    @Test fun `malformed toml metadata names the jar and hides the metadata`() {
        jar("a-good.jar", "modLoader=\"javafml\"")
        jar("bad-toml.jar", "modLoader=\"javafml\"\nsecretToken = = \"hunter2\"")
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertEquals("bad-toml.jar", failure.fileName)
        assertTrue(failure.message!!.contains("malformed mod metadata"), failure.message)
        assertTrue(failure.message!!.contains("Replace it or re-download it"), failure.message)
        assertNotNull(failure.cause)
        assertFalse(failure.message!!.contains("hunter2") || failure.message!!.contains(dir.toString()), failure.message)
        assertCode(failure, "JAR_METADATA_INVALID")
    }

    @Test fun `toml metadata with a wrong field type names the jar and keeps the cause`() {
        jar("wrong-type.jar", "mods = 123")
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertEquals("wrong-type.jar", failure.fileName)
        assertTrue(failure.message!!.contains("malformed mod metadata"), failure.message)
        assertTrue(failure.message!!.contains("Replace it or re-download it"), failure.message)
        assertIs<org.tomlj.TomlInvalidTypeException>(failure.cause)
        assertCode(failure, "JAR_METADATA_INVALID")
    }

    private fun archive(name: String, vararg entries: Pair<String, ByteArray>) {
        ZipOutputStream(Files.newOutputStream(dir.resolve(name))).use {
            for ((entryName, content) in entries) {
                it.putNextEntry(ZipEntry(entryName))
                it.write(content)
                it.closeEntry()
            }
        }
    }

    /** A scanner limit names the jar and the recovery, and keeps the original reason as its cause. */
    private fun assertLimit(failure: JarScanException, fileName: String, code: String, reason: String) {
        assertEquals(fileName, failure.fileName)
        assertTrue(failure.message!!.contains("'$fileName'"), failure.message)
        assertTrue(failure.message!!.contains("Replace it or re-download it"), failure.message)
        assertFalse(failure.message!!.contains("malformed mod metadata"), failure.message)
        assertFalse(failure.message!!.contains("hunter2") || failure.message!!.contains(dir.toString()), failure.message)
        val cause = assertNotNull(failure.cause)
        assertEquals(IllegalArgumentException::class, cause::class)
        assertEquals(reason, cause.message)
        assertCode(failure, code)
    }

    @Test fun `jar with too many entries names its basename, recovery and code`() {
        val empty = ByteArray(0)
        archive("crowded.jar", *Array(100001) { "$it" to empty })
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertLimit(failure, "crowded.jar", "JAR_TOO_MANY_ENTRIES", "Archive has too many entries")
    }

    @Test fun `oversized fabric metadata names its basename, recovery and code`() {
        val content = "hunter2".toByteArray().copyOf(1048576 + 1)
        archive("big-fabric.jar", "fabric.mod.json" to content)
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertLimit(failure, "big-fabric.jar", "JAR_METADATA_TOO_LARGE", "Metadata exceeds limit")
    }

    @Test fun `oversized manifest keeps its limit error instead of malformed metadata`() {
        archive(
            "big-manifest.jar",
            "META-INF/neoforge.mods.toml" to "[[mods]]\nmodId=\"big\"\nversion=\"\${file.jarVersion}\"".toByteArray(),
            "META-INF/MANIFEST.MF" to ByteArray(1048576 + 1) { 'a'.code.toByte() }
        )
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertLimit(failure, "big-manifest.jar", "JAR_METADATA_TOO_LARGE", "Metadata exceeds limit")
    }

    @Test fun `malformed fabric json metadata names the jar and hides the metadata`() {
        val p = dir.resolve("bad-fabric.jar")
        ZipOutputStream(Files.newOutputStream(p)).use {
            it.putNextEntry(ZipEntry("fabric.mod.json"))
            it.write("{\"id\": hunter2".toByteArray())
            it.closeEntry()
        }
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertEquals("bad-fabric.jar", failure.fileName)
        assertTrue(failure.message!!.contains("malformed mod metadata"), failure.message)
        assertFalse(failure.message!!.contains("hunter2"), failure.message)
        assertNotNull(failure.cause)
        assertCode(failure, "JAR_METADATA_INVALID")
    }

    @Test fun `path like names keep only their last component on every os`() {
        for (raw in listOf("C:\\sensitive\\hunter2\\broken.jar", "/sensitive/hunter2/broken.jar", "C:\\sensitive/hunter2\\broken.jar")) {
            val cause = java.io.IOException("$raw token=s3cret")
            val failure = JarScanException(raw, cause)
            assertEquals("broken.jar", failure.fileName)
            assertSame(cause, failure.cause)
            assertTrue(failure.message!!.contains("'broken.jar'"), failure.message)
            assertFalse(listOf("sensitive", "hunter2", "s3cret", "C:", "\\", "/").any { it in failure.message!! }, failure.message)
            assertCode(failure, "JAR_UNREADABLE")
        }
    }

    @Test fun `scanned file named like a windows path does not disclose its folders`() {
        org.junit.jupiter.api.Assumptions
            .assumeFalse(System.getProperty("os.name").startsWith("Windows"), "Windows cannot create this file name")
        jar("C:\\sensitive\\folder\\broken.jar", "modLoader=\"javafml\"")
        val failure = assertFailsWith<JarScanException> { Scanner().scan(dir) }
        assertEquals("broken.jar", failure.fileName)
        assertEquals("Unsafe JAR name", assertIs<IllegalArgumentException>(failure.cause).message)
        assertFalse(failure.message!!.contains("sensitive") || failure.message!!.contains("folder\\"), failure.message)
        assertCode(failure, "JAR_UNSAFE_NAME")
    }

    @Test fun `crafted file name cannot inject lines or grow without bound`() {
        val failure = JarScanException("evil\nINFO fake\r\u2028\u2029\u0085.jar" + "x".repeat(500), java.io.IOException("secret /home/user/token"))
        val message = failure.message!!
        assertTrue(message.none { it == '\n' || it == '\r' || it == '\u2028' || it == '\u2029' || it == '\u0085' }, message)
        assertFalse(message.contains("secret"), message)
        assertTrue(message.length < 400, message)
    }

    @Test fun `long names sharing a prefix stay distinguishable`() {
        val prefix = "p".repeat(150)
        val one = JarScanException("$prefix-1.0.0.jar", java.io.IOException("x"))
        val two = JarScanException("$prefix-1.0.1.jar", java.io.IOException("x"))
        assertNotEquals(one.message, two.message)
        assertTrue(one.message!!.contains("-1.0.0.jar"), one.message)
        assertTrue(two.message!!.contains("-1.0.1.jar"), two.message)
    }

    @Test fun `valid jars still scan in order with metadata and hashes`() {
        val b = jar("b.jar", "modLoader=\"javafml\"\n[[mods]]\nmodId=\"bee\"\nversion=\"1\"")
        val a = jar("a.jar", "modLoader=\"javafml\"\n[[mods]]\nmodId=\"ay\"\nversion=\"1\"")
        val entries = Scanner().scan(dir)
        assertEquals(listOf("a.jar", "b.jar"), entries.map { it.fileName })
        assertEquals(listOf(fileHash(a), fileHash(b)), entries.map { it.sha512 })
        assertEquals(listOf(listOf("ay"), listOf("bee")), entries.map { it.modIds })
    }

    @Test fun `symlink cannot escape mods directory`() {
        val target = Files.createTempFile("outside", ".jar")
        try {
            org.junit.jupiter.api.Assumptions
                .assumeFalse(System.getProperty("os.name").startsWith("Windows"), "Symlink creation requires Windows privileges; validate on a privileged platform runner")
            Files.createSymbolicLink(dir.resolve("escape.jar"), target)
            assertCode(assertFailsWith<JarScanException> { Scanner().scan(dir) }, "JAR_UNSAFE_NAME")
        } finally {
            Files.delete(target)
        }
    }

    @Test fun `curseforge hashes are computed only on request and leave the digest alone`() {
        val path = jar("test.jar", "modLoader=\"javafml\"")
        val plain = Scanner().scan(dir).single()
        val full = Scanner(curseForgeHashes = true).scan(dir).single()
        val bytes = Files.readAllBytes(path)
        val fingerprint = CurseForgeFingerprint(keptBytes(bytes, bytes.size).toLong()).apply { update(bytes, bytes.size) }.value()
        assertNull(plain.sha1)
        assertNull(plain.curseForgeFingerprint)
        assertEquals(
            java.security.MessageDigest
                .getInstance("SHA-1")
                .digest(bytes)
                .toHex(),
            full.sha1
        )
        assertEquals(fingerprint, full.curseForgeFingerprint)
        assertEquals(inventoryDigest(listOf(plain)), inventoryDigest(listOf(full)))
    }

    @Test fun `digest independent of enumeration order`() {
        val a = ModEntry("a.jar", "a".repeat(128), 1)
        val b = a.copy(fileName = "b.jar")
        assertEquals(inventoryDigest(listOf(a, b)), inventoryDigest(listOf(b, a)))
    }
}
