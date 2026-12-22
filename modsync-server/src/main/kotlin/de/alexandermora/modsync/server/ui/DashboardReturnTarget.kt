package de.alexandermora.modsync.server.ui

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.core.AuthenticationException
import org.springframework.security.web.AuthenticationEntryPoint
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** One path segment that names a record: plain letters, digits and `._~-`, never a lone `.` or `..`, so encoded delimiters can never pass. */
private const val RETURN_ID = "(?!\\.{1,2}\$)[A-Za-z0-9._~-]{1,128}"

/** Dashboard pages (below `/ui`) a sign-in may return to. The root is not a page and is never a return target. */
private val RETURN_PAGE = Regex("/(?:account|user-created|users(?:/new|/$RETURN_ID)?|servers/$RETURN_ID(?:/updates)?)")

/** Query keys a return target keeps: the list filter, sort, pagination and edit state. Every other parameter is dropped. */
private val RETURN_QUERY_KEYS = listOf("edit", "enabled", "page", "q", "role", "sort", "status")

/** One plain query value: letters, digits, spaces and simple punctuation, without control characters, slashes, percent signs or hashes. */
private val RETURN_VALUE = Regex("[\\p{L}\\p{N} ._,:@-]{1,200}")

/**
 * Builds the sign-in return target of a browser navigation to a protected dashboard page.
 *
 * Only GET requests that ask for an HTML document are answered, so API calls, script requests, the root and unlisted paths keep
 * their plain answers. The target is the application path plus the allowed query keys. Unknown parameters are dropped, so a
 * sensitive value never reaches the redirect. A repeated or malformed allowed parameter makes the target ambiguous, so the whole
 * target is dropped rather than guessed.
 *
 * @param request Incoming request.
 * @return The application path with its allowed query, such as `/users?page=2`, or null when there is no return target.
 */
fun returnTargetOf(request: HttpServletRequest): String? {
    val page = pageOf(request) ?: return null
    val parameters = request.parameterMap
    val query = mutableListOf<String>()
    for (key in RETURN_QUERY_KEYS) {
        val values = parameters[key] ?: continue
        val value = values.singleOrNull()?.takeIf { RETURN_VALUE.matches(it) } ?: return null
        query += "$key=${URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")}"
    }
    return if (query.isEmpty()) page else "$page?${query.joinToString("&")}"
}

/**
 * The application path of a page navigation to an allowed dashboard page, or null for any other request.
 *
 * @param request Incoming request.
 * @return The path below `/ui`, such as `/servers/s1/updates`, or null.
 */
private fun pageOf(request: HttpServletRequest): String? {
    val uri = request.requestURI
    if (request.method != "GET" || !uri.startsWith("/ui/") || !isDocumentRequest(request)) return null
    return uri.removePrefix("/ui").takeIf { RETURN_PAGE.matches(it) }
}

/**
 * True when the browser asks for a page document: `Accept` names HTML, and the fetch destination, when the browser sends one, is a
 * document.
 *
 * @param request Incoming request.
 * @return Whether the request is a page navigation.
 */
private fun isDocumentRequest(request: HttpServletRequest): Boolean {
    val accept = request.getHeader("Accept") ?: return false
    val destination = request.getHeader("Sec-Fetch-Dest") ?: "document"
    return accept.contains("text/html") && destination == "document"
}

/**
 * The fixed local sign-in address that carries a return target.
 *
 * The target is encoded once, so the browser reads it back unchanged. Fragments are never sent to the server; the browser keeps
 * them on this redirect and the sign-in page carries them over.
 *
 * @param target Application path with its query, from [returnTargetOf].
 * @return `/ui/login?returnUrl=…`.
 */
fun signInUrlFor(target: String): String = "/ui/login?returnUrl=" + URLEncoder.encode(target, StandardCharsets.UTF_8)

/**
 * Sends an anonymous browser navigation to a protected dashboard page to sign-in, with that page as the return target.
 *
 * Every other request is handed to [fallback], so API calls, script requests, the root and unlisted paths keep their answers.
 *
 * @property fallback Entry point for requests that have no return target.
 */
class ReturnTargetEntryPoint(
    private val fallback: AuthenticationEntryPoint
) : AuthenticationEntryPoint {
    /**
     * Redirects a page navigation to sign-in with its return target, or delegates to [fallback].
     *
     * @param request Denied request.
     * @param response Response that receives the redirect.
     * @param authException Why the request was denied.
     */
    override fun commence(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authException: AuthenticationException
    ) {
        val target = returnTargetOf(request)
        if (target == null) {
            fallback.commence(request, response, authException)
            return
        }
        response.status = HttpServletResponse.SC_FOUND
        response.setHeader("Location", signInUrlFor(target))
    }
}
