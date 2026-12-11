package de.alexandermora.modsync.agent

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

/** File systems on which a lock taken here may be invisible to the machine running Minecraft. */
private val REMOTE_FILE_SYSTEMS = setOf("nfs", "nfs4", "cifs", "smbfs", "smb3", "9p", "fuse.sshfs")

/** The agent cannot tell whether the server is running, so it must not change anything. */
class ServerStateUnknown(
    message: String
) : IllegalStateException(message)

/**
 * Runs an action only while the Minecraft server of a world is stopped, and keeps it stopped meanwhile.
 *
 * A running server holds an exclusive lock on `<world>/session.lock`. This takes a shared lock on the same file, which
 * fails while the server runs and makes a server started during the action exit with "already locked". Read access to
 * the file is enough.
 *
 * @param world World directory of the server.
 * @param action Work that needs the server stopped.
 * @return Result of the action, or null when the server is running and the action did not run.
 * @throws ServerStateUnknown when there is no lock file to check, it cannot be read, or it is on a network file system.
 */
fun <T : Any> whileServerStopped(
    world: Path,
    action: () -> T
): T? {
    val file = world.resolve("session.lock")
    if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw ServerStateUnknown("The world has no readable session.lock")
    val channel =
        try {
            if (Files.getFileStore(file).type().lowercase() in REMOTE_FILE_SYSTEMS) {
                throw ServerStateUnknown("The world is on a network file system, where the server lock cannot be trusted")
            }
            FileChannel.open(file, READ, NOFOLLOW_LINKS)
        } catch (_: IOException) {
            throw ServerStateUnknown("The agent may not read the world's session.lock")
        }
    return channel.use {
        val lock =
            try {
                it.tryLock(0, Long.MAX_VALUE, true)
            } catch (_: OverlappingFileLockException) {
                null
            }
        lock?.use { action() }
    }
}
