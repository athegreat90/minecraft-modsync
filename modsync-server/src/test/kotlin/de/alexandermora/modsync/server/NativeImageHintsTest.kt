package de.alexandermora.modsync.server

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.aot.hint.MemberCategory
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.TypeReference
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates

class NativeImageHintsTest {
    private val hints = RuntimeHints().also { NativeImageHints().registerHints(it, javaClass.classLoader) }

    @Test
    fun `registers the Tomcat protocol classes Tomcat configures by reflection`() {
        listOf("org.apache.coyote.AbstractProtocol", "org.apache.coyote.http11.AbstractHttp11Protocol", "org.apache.coyote.http11.Http11NioProtocol")
            .forEach { assertTrue(hinted(it), it) }
    }

    @Test
    fun `registers the MXBean data types and the Java parameter types`() {
        listOf("java.lang.management.MemoryUsage", "java.lang.management.ThreadInfo", "java.lang.reflect.Parameter", "java.lang.reflect.Executable")
            .forEach { assertTrue(hinted(it), it) }
    }

    @Test
    fun `registers no package wide hint`() {
        assertTrue(hints.reflection().typeHints().count() <= 12, "keep the hints to the classes a native run needed")
    }

    private fun hinted(type: String) =
        RuntimeHintsPredicates
            .reflection()
            .onType(TypeReference.of(type))
            .withMemberCategory(MemberCategory.INVOKE_PUBLIC_METHODS)
            .test(hints)
}
