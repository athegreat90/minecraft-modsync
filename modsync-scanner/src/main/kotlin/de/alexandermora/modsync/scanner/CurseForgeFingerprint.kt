package de.alexandermora.modsync.scanner

private const val MIX = 0x5bd1e995
private const val SEED = 1
private const val BLOCK_BYTES = 4
private const val BYTE_MASK = 0xff
private const val UNSIGNED_INT_MASK = 0xffffffffL
private const val BLOCK_SHIFT = 24
private const val FIRST_FINAL_SHIFT = 13
private const val LAST_FINAL_SHIFT = 15

/** Tab, line feed, carriage return and space: CurseForge leaves them out of a fingerprint. */
private val IGNORED_BYTES = byteArrayOf(0x09, 0x0A, 0x0D, 0x20)

/**
 * Counts the bytes of a chunk that take part in a fingerprint.
 *
 * @param buffer Chunk of file content.
 * @param count Number of valid bytes at the start of [buffer].
 * @return How many of them are not ignored.
 */
internal fun keptBytes(
    buffer: ByteArray,
    count: Int
): Int = (0 until count).count { buffer[it] !in IGNORED_BYTES }

/**
 * Incremental CurseForge file fingerprint: 32-bit MurmurHash2 with seed 1 over the content without whitespace bytes,
 * read little-endian.
 *
 * It is a lookup key only, never proof of integrity. MurmurHash2 mixes the total length in first, so the caller counts
 * the kept bytes in a first pass over the file and feeds the content in a second one.
 *
 * @param keptLength Total [keptBytes] of the whole file.
 */
internal class CurseForgeFingerprint(keptLength: Long) {
    private var hash = SEED xor keptLength.toInt()
    private var block = 0
    private var filled = 0

    /**
     * Adds the next chunk of the file.
     *
     * @param buffer Chunk of file content.
     * @param count Number of valid bytes at the start of [buffer].
     */
    fun update(
        buffer: ByteArray,
        count: Int
    ) {
        for (index in 0 until count) {
            val byte = buffer[index]
            if (byte in IGNORED_BYTES) continue
            block = block or ((byte.toInt() and BYTE_MASK) shl (Byte.SIZE_BITS * filled))
            if (++filled == BLOCK_BYTES) mixBlock()
        }
    }

    /**
     * Finishes the hash; the instance is not changed.
     *
     * @return The fingerprint as an unsigned 32-bit value.
     */
    fun value(): Long {
        var result = if (filled > 0) (hash xor block) * MIX else hash
        result = (result xor (result ushr FIRST_FINAL_SHIFT)) * MIX
        result = result xor (result ushr LAST_FINAL_SHIFT)
        return result.toLong() and UNSIGNED_INT_MASK
    }

    /** Folds a full 4-byte block into the hash. */
    private fun mixBlock() {
        var key = block * MIX
        key = (key xor (key ushr BLOCK_SHIFT)) * MIX
        hash = (hash * MIX) xor key
        block = 0
        filled = 0
    }
}
