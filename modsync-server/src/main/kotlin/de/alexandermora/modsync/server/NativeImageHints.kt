package de.alexandermora.modsync.server

import org.springframework.aot.hint.MemberCategory
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.RuntimeHintsRegistrar
import org.springframework.aot.hint.TypeReference

/**
 * GraalVM native-image reflection that Spring AOT and the reachability metadata do not infer.
 *
 * Tomcat configures its connector by calling the protocol's public getters and setters through reflection, and the
 * Tomcat version pinned in `build.gradle.kts` is newer than the one the Spring Boot hints were written for. Each entry
 * is a class a native run was observed to need, never a package, so the image stays small.
 *
 * Micrometer's Tomcat metrics read the platform MBean server, whose MXBean introspection maps these data types by reflection.
 *
 * kotlin-reflect reads Java parameter names through `Parameter.getName()`, found by reflection.
 */
class NativeImageHints : RuntimeHintsRegistrar {
    override fun registerHints(hints: RuntimeHints, classLoader: ClassLoader?) {
        (TOMCAT_PROTOCOL_TYPES + MXBEAN_DATA_TYPES + KOTLIN_REFLECT_JAVA_TYPES).forEach { name ->
            hints.reflection().registerType(TypeReference.of(name)) { type -> type.withMembers(MemberCategory.INVOKE_PUBLIC_METHODS) }
        }
    }

    private companion object {
        val TOMCAT_PROTOCOL_TYPES =
            listOf(
                "org.apache.coyote.AbstractProtocol",
                "org.apache.coyote.http11.AbstractHttp11Protocol",
                "org.apache.coyote.http11.Http11NioProtocol"
            )
        val KOTLIN_REFLECT_JAVA_TYPES = listOf("java.lang.reflect.Parameter", "java.lang.reflect.Executable")
        val MXBEAN_DATA_TYPES =
            listOf(
                "java.lang.management.MemoryUsage",
                "java.lang.management.ThreadInfo",
                "java.lang.management.MonitorInfo",
                "java.lang.management.LockInfo",
                "java.lang.management.MemoryNotificationInfo"
            )
    }
}
