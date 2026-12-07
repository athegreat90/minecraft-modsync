package de.alexandermora.modsync.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProviderEnvironmentTest {
    private val r = SideSupport.REQUIRED
    private val o = SideSupport.OPTIONAL
    private val u = SideSupport.UNSUPPORTED
    private val x = SideSupport.UNKNOWN

    /** Pins the whole table of declared sides, so a change of meaning shows up here. */
    @Test fun `declared sides map to one classification each`() {
        val expected =
            listOf(
                Triple(r, r, Classification.BOTH_REQUIRED),
                Triple(r, o, Classification.CLIENT_REQUIRED),
                Triple(r, u, Classification.CLIENT_REQUIRED),
                Triple(o, r, Classification.CLIENT_OPTIONAL),
                Triple(o, o, Classification.CLIENT_OPTIONAL),
                Triple(o, u, Classification.CLIENT_OPTIONAL),
                Triple(u, r, Classification.SERVER_ONLY),
                Triple(u, o, Classification.SERVER_ONLY)
            )
        expected.forEach { (client, server, result) -> assertEquals(result, ProviderEnvironment(client, server).classification(), "$client/$server") }
    }

    /** An unknown side, or a project supporting neither, decides nothing. */
    @Test fun `an unknown side or no supported side implies nothing`() {
        assertNull(ProviderEnvironment(u, u).classification())
        SideSupport.entries.forEach {
            assertNull(ProviderEnvironment(x, it).classification())
            assertNull(ProviderEnvironment(it, x).classification())
        }
    }

    /** The provider's wording is read case-insensitively and anything else is unknown. */
    @Test fun `provider wording is parsed leniently`() {
        assertEquals(r, SideSupport.parse("required"))
        assertEquals(u, SideSupport.parse("UNSUPPORTED"))
        assertEquals(x, SideSupport.parse("surprise"))
        assertEquals(x, SideSupport.parse(null))
    }
}
