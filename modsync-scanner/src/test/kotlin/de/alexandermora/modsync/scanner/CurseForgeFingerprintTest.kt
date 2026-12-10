package de.alexandermora.modsync.scanner

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class CurseForgeFingerprintTest {
    private fun fingerprint(
        data: ByteArray,
        chunk: Int = 65536
    ): Long {
        val hash = CurseForgeFingerprint(keptBytes(data, data.size).toLong())
        var offset = 0
        while (offset < data.size) {
            val part = data.copyOfRange(offset, minOf(offset + chunk, data.size))
            hash.update(part, part.size)
            offset += part.size
        }
        return hash.value()
    }

    private val big = ByteArray(200_000) { ((it * 31 + 7) % 256).toByte() }

    /** Vectors computed with an independent Python implementation of the same algorithm. */
    @Test
    fun matchesReferenceVectors() {
        assertEquals(1540447798L, fingerprint(ByteArray(0)))
        assertEquals(626045324L, fingerprint("a".toByteArray()))
        assertEquals(1692487918L, fingerprint("ab".toByteArray()))
        assertEquals(1621425345L, fingerprint("abc".toByteArray()))
        assertEquals(3376380438L, fingerprint("abcd".toByteArray()))
        assertEquals(3469237630L, fingerprint("abcde".toByteArray()))
        assertEquals(2094645347L, fingerprint(ByteArray(256) { it.toByte() }))
        assertEquals(3377836488L, fingerprint(big))
    }

    /** Bytes with the high bit set must be read unsigned, and the arithmetic must wrap at 32 bits. */
    @Test
    fun highBytesOverflowLikeUnsignedArithmetic() = assertEquals(1038016220L, fingerprint(byteArrayOf(-1, -2, -128, -127, -1, -1, -1)))

    @Test
    fun whitespaceBytesAreIgnored() {
        assertEquals(fingerprint(ByteArray(0)), fingerprint(" \t\r\n".toByteArray()))
        assertEquals(fingerprint("abcde".toByteArray()), fingerprint("a b\tc\r\nd e".toByteArray()))
    }

    @Test
    fun chunkBoundariesDoNotChangeTheResult() = listOf(1, 3, 7, 4096).forEach { assertEquals(3377836488L, fingerprint(big, it)) }
}
