package de.alexandermora.modsync.scanner

import de.alexandermora.modsync.domain.safeFileName
import de.alexandermora.modsync.domain.validHash
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.time.Duration
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

private const val MAX_DOWNLOAD_BYTES = 536_870_912L
private const val MAX_ARCHIVE_ENTRIES = 100_000
private const val MAX_EXPANDED_BYTES = 1_073_741_824L
private const val BUFFER = 65_536
private const val OK = 200

/**
 * One file change inside a mods directory.
 *
 * @property fileName File name inside the mods directory.
 * @property before SHA-512 the file must have before the change, or null when it must not exist.
 * @property after SHA-512 of the file to put there, or null when the file is removed.
 */
data class FileChange(
    val fileName: String,
    val before: String?,
    val after: String?
)

/**
 * The file operations of one batch of changes to a mods directory, shared by the client installer and the agent.
 *
 * The caller owns the order of the steps and the journal that makes the batch recoverable: stage the new files, [backUp]
 * the originals, write the journal, then [apply]; [restore] undoes a batch from its journal and backups. Nothing is ever
 * overwritten unless it has exactly the content the caller expects.
 *
 * @property mods The mods directory being changed.
 * @property staged Directory holding the verified new files; it must be on the same file system as [mods].
 * @property backups Directory for the copies of replaced and removed files.
 */
class ModDirectoryTransaction(
    private val mods: Path,
    private val staged: Path,
    private val backups: Path
) {
    /** Resolves a mod file name, refusing unsafe names and symbolic links. */
    private fun target(name: String): Path {
        require(safeFileName(name))
        return mods.resolve(name).also { require(!Files.isSymbolicLink(it)) }
    }

    private fun hashOf(path: Path): String? = if (Files.exists(path, NOFOLLOW_LINKS)) fileHash(path) else null

    /**
     * Copies every file that is about to be replaced or removed and verifies each copy.
     *
     * @param changes Planned changes.
     */
    fun backUp(changes: List<FileChange>) {
        changes.filter { it.before != null }.forEach {
            val copy = backups.resolve(it.fileName)
            Files.copy(target(it.fileName), copy)
            require(fileHash(copy) == it.before) { "Backup integrity failure" }
        }
    }

    /**
     * Removes and moves files into place, one at a time, each only if it is still as expected.
     *
     * @param changes Planned changes.
     */
    fun apply(changes: List<FileChange>) {
        changes.forEach {
            val file = target(it.fileName)
            require(hashOf(file) == it.before) { "File changed during apply" }
            if (it.after == null) Files.delete(file) else Files.move(staged.resolve(it.fileName), file, ATOMIC_MOVE, REPLACE_EXISTING)
        }
    }

    /**
     * Puts the directory back as it was before the changes, also when only some of them happened.
     *
     * Every file and backup is checked before the first one is touched, so a file somebody edited afterwards is never
     * overwritten.
     *
     * @param changes Changes recorded in the journal.
     */
    fun restore(changes: List<FileChange>) {
        require(!Files.isSymbolicLink(backups))
        changes.forEach {
            val hash = hashOf(target(it.fileName))
            require(hash == null || hash == it.before || hash == it.after) { "Rollback would overwrite a locally modified file" }
            if (it.before != null) {
                val copy = backups.resolve(it.fileName)
                require(!Files.isSymbolicLink(copy) && fileHash(copy) == it.before) { "Backup integrity failure" }
            }
        }
        changes.forEach {
            val file = target(it.fileName)
            if (it.before == null) {
                Files.deleteIfExists(file)
            } else {
                // Not createTempFile: it makes owner-only files, which a Minecraft server running as another user cannot read.
                val temp = mods.resolve(".rollback-${UUID.randomUUID()}.tmp")
                Files.copy(backups.resolve(it.fileName), temp)
                Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
            }
        }
    }
}

/**
 * What a downloaded file must be.
 *
 * @property url Address on the Modrinth CDN, or null for files that have to be downloaded by hand.
 * @property size Exact size in bytes.
 * @property sha512 Expected hash.
 */
data class ExpectedDownload(
    val url: String?,
    val size: Long,
    val sha512: String
)

/**
 * Downloads a mod from the official Modrinth CDN into a new file and validates it.
 *
 * Accepts only HTTPS, enforces the declared size, and checks the SHA-512 and archive integrity. The downloaded JAR is
 * never executed.
 *
 * @param client HTTP client that does not follow redirects.
 * @param expected Address, size and hash.
 * @param target File to create; it must not exist.
 */
fun downloadMod(
    client: HttpClient,
    expected: ExpectedDownload,
    target: Path
) {
    val uri = URI(expected.url ?: error("Manual artifact required"))
    require(officialCdn(uri)) { "Download must use official HTTPS Modrinth CDN" }
    require(expected.size in 1..MAX_DOWNLOAD_BYTES && validHash(expected.sha512))
    val request =
        HttpRequest
            .newBuilder(uri)
            .timeout(Duration.ofMinutes(5))
            .header("User-Agent", "Minecraft-ModSync/0.19.2")
            .build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
    response.body().use { input ->
        require(response.statusCode() == OK) { "Download failed: HTTP ${response.statusCode()}" }
        Files.newOutputStream(target, CREATE_NEW, WRITE).use { output ->
            val buffer = ByteArray(BUFFER)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= expected.size)
                output.write(buffer, 0, count)
            }
            require(total == expected.size) { "Truncated artifact" }
        }
    }
    require(fileHash(target) == expected.sha512) { "Artifact hash mismatch" }
    validateArchive(target)
}

private fun officialCdn(uri: URI): Boolean {
    val secure = uri.scheme == "https" && uri.userInfo == null && uri.port in setOf(-1, 443)
    return secure && uri.host == "cdn.modrinth.com" && uri.path.startsWith("/data/")
}

/**
 * Checks that a downloaded file is an intact ZIP/JAR without extracting or executing it.
 *
 * Bounds the entry count and expanded size, and compares each entry size and CRC-32 against its header.
 *
 * @param path ZIP/JAR file to check.
 * @throws IllegalArgumentException when a limit is exceeded or integrity fails.
 */
fun validateArchive(path: Path) {
    ZipFile(path.toFile()).use { zip ->
        require(zip.size() <= MAX_ARCHIVE_ENTRIES)
        var expanded = 0L
        zip.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
            expanded += checkEntry(zip, entry, MAX_EXPANDED_BYTES - expanded)
        }
    }
}

/** Reads one entry, at most [allowed] bytes of it, and returns its size once it matches its header. */
private fun checkEntry(
    zip: ZipFile,
    entry: ZipEntry,
    allowed: Long
): Long {
    require(entry.size in 0..MAX_EXPANDED_BYTES)
    val crc = CRC32()
    var size = 0L
    zip.getInputStream(entry).use { input ->
        val buffer = ByteArray(BUFFER)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            size += count
            require(size <= allowed)
            crc.update(buffer, 0, count)
        }
    }
    require(size == entry.size && crc.value == entry.crc) { "Archive integrity failure" }
    return size
}
