package de.alexandermora.modsync.client

import de.alexandermora.modsync.domain.ModEntry
import de.alexandermora.modsync.domain.PlanOperation
import de.alexandermora.modsync.protocol.ServerInfo

/**
 * Plain-text layouts of the client commands that people read.
 *
 * Every value may come from a server, a plan file or a JAR, so it is untrusted: control and formatting characters
 * (including the ANSI escape), line separators and unpaired surrogates are printed as `?`. Lines stay within 80 columns
 * without dropping text. No color or other escape sequence is ever written.
 */
internal object CliOutput {
    private const val COLUMNS = 80

    /** Code points from here on are counted as two columns, which may wrap early but never too late. */
    private const val FIRST_WIDE = 0x1100

    private val UNPRINTABLE =
        setOf(Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SURROGATE)
            .map { it.toInt() }
            .toSet()

    /**
     * Prints each server with its id and game target, followed by its published revision and inventory time when known.
     *
     * @param servers Servers visible to the authenticated user.
     */
    fun servers(servers: List<ServerInfo>) {
        if (servers.isEmpty()) println("No servers are visible to this account")
        servers.forEach { server ->
            line(server.name)
            line("ID: ${server.id}", "  ")
            line("Minecraft ${server.minecraftVersion}, ${server.loader}${server.loaderVersion?.let { " $it" }.orEmpty()}", "  ")
            server.publishedRevision?.let { line("Published revision: $it", "  ") }
            server.inventoryAt?.let { line("Inventory: $it${if (server.inventoryStale) " (stale)" else ""}", "  ") }
        }
    }

    /**
     * Prints each mod file with the ids and versions it declares.
     *
     * @param mods Scanned inventory of a `mods` directory.
     */
    fun mods(mods: List<ModEntry>) {
        if (mods.isEmpty()) println("No mods found in this instance")
        mods.forEach { entry ->
            line(entry.fileName)
            val declared =
                entry.mods
                    .map { mod -> mod.id + mod.version?.let { " $it" }.orEmpty() }
                    .ifEmpty { entry.modIds }
                    .ifEmpty { listOf("(no mod metadata)") }
            declared.forEach { line(it, "  ") }
        }
    }

    /**
     * Prints each planned operation with its file name and, indented below, its reason.
     *
     * @param operations Operations of a sync plan, in plan order.
     */
    fun operations(operations: List<PlanOperation>) {
        if (operations.isEmpty()) println("No operations planned")
        operations.forEach {
            line("${it.kind} ${it.fileName}")
            line(it.reason, "  ")
        }
    }

    /** Prints [text] after [indent], wrapping at a space when possible; continuation lines are indented further. */
    private fun line(
        text: String,
        indent: String = ""
    ) {
        val safe = sanitize(text)
        var start = 0
        var prefix = indent
        do {
            var end = fitting(safe, start, COLUMNS - prefix.length)
            if (end < safe.length) end = breakingPoint(safe, start, end)
            println(prefix + safe.substring(start, end))
            start = end
            while (start < safe.length && safe[start] == ' ') start++
            prefix = "$indent    "
        } while (start < safe.length)
    }

    /**
     * End index of the longest part of [text] from [start] that fits in [columns], never splitting a surrogate pair.
     * At least one code point is taken, so that wrapping always advances.
     */
    private fun fitting(
        text: String,
        start: Int,
        columns: Int
    ): Int {
        var end = start
        var used = 0
        while (end < text.length) {
            val codePoint = text.codePointAt(end)
            used += if (codePoint < FIRST_WIDE) 1 else 2
            if (used > columns && end > start) break
            end += Character.charCount(codePoint)
        }
        return end
    }

    /** Index of the last space after [start] and up to [end], or [end] without one; never looks before [start]. */
    private fun breakingPoint(
        text: String,
        start: Int,
        end: Int
    ): Int {
        var space = end
        while (space > start && text[space] != ' ') space--
        return if (space > start) space else end
    }

    private fun sanitize(text: String): String {
        val safe = StringBuilder(text.length)
        text.codePoints().forEach { safe.appendCodePoint(if (Character.getType(it) in UNPRINTABLE) '?'.code else it) }
        return safe.toString()
    }
}
