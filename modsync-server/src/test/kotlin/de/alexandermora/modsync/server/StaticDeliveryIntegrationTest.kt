package de.alexandermora.modsync.server

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.mariadb.MariaDBContainer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Verifies how the administration UI files are delivered: text compression and the cache policy of fingerprinted versus mutable files. */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StaticDeliveryIntegrationTest {
    companion object {
        @Container @JvmField
        val database = MariaDBContainer("mariadb:11.4.14")

        private val hashedAsset = Regex("""(?:src|href)="((?:main|chunk|styles)-[A-Za-z0-9_-]{8}\.(?:js|css))"""")
        private val fontUrl = Regex("""media/roboto-[A-Za-z0-9_-]+\.woff2""")
    }

    private val state: Path = Files.createTempDirectory("modsync-static-test")
    private lateinit var context: ConfigurableApplicationContext
    private lateinit var base: String
    private val adminPassword = "fixture-only-bootstrap-password"
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    /** Starts the full application against MariaDB. */
    @BeforeAll fun start() {
        val passwordFile = state.resolve("bootstrap-password")
        Files.writeString(passwordFile, adminPassword)
        context =
            SpringApplicationBuilder(ServerApplication::class.java).run(
                "--server.port=0",
                "--server.servlet.session.cookie.secure=false",
                "--spring.datasource.url=${database.jdbcUrl}",
                "--spring.datasource.username=${database.username}",
                "--spring.datasource.password=${database.password}",
                "--modsync.bootstrap-password-file=$passwordFile"
            )
        base = "http://127.0.0.1:${requireNotNull((context as WebServerApplicationContext).webServer).port}"
    }

    /** Stops the application. */
    @AfterAll fun stop() {
        context.close()
        state.toFile().deleteRecursively()
    }

    private fun get(
        path: String,
        acceptEncoding: String? = null
    ): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(URI("$base$path"))
        acceptEncoding?.let { request.header("Accept-Encoding", it) }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun HttpResponse<*>.header(name: String): String? = headers().firstValue(name).orElse(null)

    /** The fingerprinted files the application shell references, discovered from the shell itself. */
    private fun fingerprinted(): List<String> {
        val shell = String(get("/ui/index.html").body(), Charsets.UTF_8)
        val found = hashedAsset.findAll(shell).map { it.groupValues[1] }.toList()
        assertTrue(found.any { it.endsWith(".js") } && found.any { it.endsWith(".css") }, "no fingerprinted script and style in $found")
        return found
    }

    /** Fingerprinted scripts and styles are cached for a year as immutable. */
    @Test fun fingerprintedAssetsAreImmutable() {
        for (name in fingerprinted()) {
            val response = get("/ui/$name")
            assertEquals(200, response.statusCode(), name)
            val cache = requireNotNull(response.header("Cache-Control"), { "no Cache-Control for $name" })
            assertTrue(cache.contains("max-age=31536000"), "$name: $cache")
            assertTrue(cache.contains("immutable"), "$name: $cache")
            assertTrue(cache.contains("public"), "$name: $cache")
            assertFalse(cache.contains("no-cache"), "$name: $cache")
        }
    }

    /** The shell and every file without a fingerprint keep revalidating on each use. */
    @Test fun mutableFilesStillRevalidate() {
        for (path in listOf("/ui/index.html", "/ui/favicon.ico")) {
            val response = get(path)
            assertEquals(200, response.statusCode(), path)
            val cache = requireNotNull(response.header("Cache-Control"), { "no Cache-Control for $path" })
            assertTrue(cache.contains("no-cache"), "$path: $cache")
            assertFalse(cache.contains("immutable"), "$path: $cache")
        }
        // The single-page-application fallback serves the same shell through a forward and must not become immutable either.
        val fallback = requireNotNull(get("/ui/login").header("Cache-Control"))
        assertFalse(fallback.contains("immutable"), fallback)
    }

    /**
     * Text files above the minimum response size are gzip-compressed for clients that accept it, with Vary so shared caches keep both variants.
     * The prerendered shell of a production build is far larger than the threshold; a small development shell is correctly sent as is.
     */
    @Test fun textIsCompressedWhenAccepted() {
        var compressed = 0
        for (path in listOf("/ui/index.html") + fingerprinted().map { "/ui/$it" }) {
            if (get(path).body().size < 1024) continue
            val response = get(path, acceptEncoding = "gzip")
            assertEquals(200, response.statusCode(), path)
            assertEquals("gzip", response.header("Content-Encoding"), path)
            assertTrue(requireNotNull(response.header("Vary"), { "no Vary for $path" }).contains("Accept-Encoding", ignoreCase = true), path)
            compressed++
        }
        assertTrue(compressed >= 2, "expected the bundles to be compressed, only $compressed were")
    }

    /** Clients that do not ask for compression receive the plain bytes. */
    @Test fun textIsPlainWithoutAcceptEncoding() {
        for (path in listOf("/ui/index.html") + fingerprinted().map { "/ui/$it" }) {
            assertNull(get(path).header("Content-Encoding"), path)
        }
    }

    /** The font files the built stylesheet references, discovered from the stylesheet itself. */
    private fun fonts(): List<String> {
        val css = String(get("/ui/" + fingerprinted().first { it.endsWith(".css") }).body(), Charsets.UTF_8)
        assertFalse(css.contains("fonts.googleapis") || css.contains("fonts.gstatic"), "the stylesheet must not use Google's servers")
        val found =
            fontUrl
                .findAll(css)
                .map { it.value }
                .distinct()
                .toList()
        assertEquals(2, found.size, "expected the latin and latin-ext files, got $found")
        return found
    }

    /** The sign-in page needs the fonts before there is a session: public, typed as WOFF2, immutable and not re-compressed. */
    @Test fun fontsAreServedAnonymouslyAndImmutable() {
        for (name in fonts()) {
            val response = get("/ui/$name", acceptEncoding = "gzip")
            assertEquals(200, response.statusCode(), name)
            assertEquals("font/woff2", response.header("Content-Type"), name)
            assertEquals("wOF2", String(response.body(), 0, 4, Charsets.US_ASCII), name)
            assertNull(response.header("Content-Encoding"), name)
            val cache = requireNotNull(response.header("Cache-Control"), { "no Cache-Control for $name" })
            assertTrue(cache.contains("max-age=31536000") && cache.contains("immutable"), "$name: $cache")
        }
    }

    /** The font license ships with the fonts, and self-hosting needed no change to the Content Security Policy. */
    @Test fun fontLicenseShipsAndPolicyStaysStrict() {
        val license = get("/ui/media/OFL.txt")
        assertEquals(200, license.statusCode())
        assertTrue(String(license.body(), Charsets.UTF_8).contains("SIL OPEN FONT LICENSE"))
        assertEquals(
            "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self'; frame-ancestors 'none'; form-action 'self'",
            get("/ui/index.html").header("Content-Security-Policy")
        )
    }

    /** The public font paths open nothing else below `/ui/media/`. */
    @Test fun otherMediaPathsStayProtected() {
        val response = get("/ui/media/anything.json")
        assertEquals(302, response.statusCode())
        assertTrue(requireNotNull(response.header("Location")).endsWith("/ui/login"))
    }

    /** Traversal, encoded separators and nested paths never turn the public font patterns into a way in. */
    @Test fun fontPatternsCannotBeWalkedOutOf() {
        val refused = listOf("/ui/media/..;/x.txt", "/ui/media/..%2Fapi%2Fx.txt", "/ui/media/%2e%2e/x.woff2", "/ui/media/../api/x.txt")
        for (path in refused) assertEquals(400, get(path).statusCode(), path)
        assertEquals(302, get("/ui/media/sub/a.woff2").statusCode())
        val missing = get("/ui/media/missing.woff2")
        assertEquals(404, missing.statusCode())
        assertFalse(missing.header("Cache-Control").orEmpty().contains("immutable"))
    }

    /** The authenticated JSON API and the bearer API keep their previous behaviour. */
    @Test fun apisAreUnchanged() {
        val browser = TestBrowser(base)
        assertEquals("/ui", browser.signIn("admin", adminPassword).location())
        val overview = browser.json("GET", "/ui/api/overview")
        assertEquals(200, overview.statusCode())
        assertTrue(
            overview
                .headers()
                .firstValue("Cache-Control")
                .get()
                .contains("no-store")
        )
        assertNull(overview.headers().firstValue("Content-Encoding").orElse(null))
        assertEquals(200, TestBrowser(base).json("GET", "/api/v1/info").statusCode())
    }
}
