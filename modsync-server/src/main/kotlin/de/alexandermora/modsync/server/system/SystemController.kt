package de.alexandermora.modsync.server.system

import de.alexandermora.modsync.protocol.Capabilities
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.springframework.core.io.ClassPathResource
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * REST endpoints for public server capabilities and the OpenAPI document.
 *
 * Both routes are public (no bearer token).
 *
 * @property settings Read access to the stored system settings.
 * @property json Wire-format JSON used to serve the OpenAPI document.
 */
@RestController
@RequestMapping("/api/v1")
class SystemController(private val settings: SystemSettingRepository, private val json: Json) {
    /**
     * Describes the control plane for client discovery and compatibility checks.
     *
     * @return Capabilities including the control-plane id.
     */
    @GetMapping("/info")
    fun info(): Capabilities =
        Capabilities(settings.findById(CONTROL_PLANE_ID).orElseThrow().value)

    /**
     * Serves the bundled OpenAPI description of the REST API.
     *
     * @return The OpenAPI document as JSON.
     */
    @GetMapping("/openapi.json")
    fun openapi(): JsonElement =
        ClassPathResource("openapi.json").inputStream.use { json.parseToJsonElement(it.readBytes().toString(Charsets.UTF_8)) }
}
