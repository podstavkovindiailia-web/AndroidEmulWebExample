package io.androidemul.mcp

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import io.androidemul.adb.AdbClient
import io.androidemul.api.BodyDto
import io.androidemul.api.RequestDetails
import io.androidemul.api.RequestSummary
import io.androidemul.api.RuleDto
import io.androidemul.proxy.AppControl
import io.androidemul.proxy.InterceptionService
import io.androidemul.proxy.MockRule
import io.androidemul.stream.DeviceSessionManager
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification
import io.modelcontextprotocol.spec.McpSchema.CallToolResult
import io.modelcontextprotocol.spec.McpSchema.ImageContent
import io.modelcontextprotocol.spec.McpSchema.Tool
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.Base64

/** The interception API as MCP tools. */
@Component
class McpTools(
    private val adb: AdbClient,
    private val interception: InterceptionService,
    private val apps: AppControl,
    objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    /** A typo in a rule field must be reported, not silently ignored. */
    private val strict = objectMapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    private val mapper = objectMapper

    fun specifications(): List<SyncToolSpecification> = listOf(
        tool("list_devices", "List connected Android devices and whether interception is on.", readOnly = true) {
            json(adb.devices().map { mapOf("serial" to it.serial, "state" to it.state, "model" to it.model, "interception" to interception.status(it.serial)) })
        },
        tool(
            "start_interception",
            "Route the device's HTTP(S) traffic through the intercepting proxy and install its CA certificate. The proxy setting is restored by " +
                "stop_interception. Calling it again retries hosts whose apps refused the certificate. May take up to a minute.",
            SERIAL, idempotent = true,
        ) { json(interception.start(serial(it))) },
        tool("stop_interception", "Stop intercepting and restore the device's previous proxy setting.", SERIAL, idempotent = true) {
            json(interception.stop(serial(it)))
        },
        tool(
            "traffic_summary",
            "See what the apps on the device send: captured requests grouped by method, host and path with counts, statuses and the id of the latest one. " +
                "Start here to find the API of an app.",
            SERIAL, readOnly = true,
        ) { args -> json(interception.traffic.endpoints((args["serial"] as String?)?.let { serial(args) })) },
        tool(
            "list_requests",
            "List captured requests, newest first: id, method, url, status, the applied rule, errors.",
            SERIAL + mapOf(
                "query" to string("Substring of \"METHOD url\", e.g. \"api.example.com\" or \"POST https\""),
                "text" to string("Substring to look up in the URL, headers and bodies of requests and responses, e.g. a value seen on the screen"),
                "limit" to mapOf("type" to "integer", "minimum" to 1, "maximum" to 200, "description" to "Default 50"),
            ),
            readOnly = true,
        ) { args ->
            val serial = (args["serial"] as String?)?.let { serial(args) }
            json(interception.traffic.find(serial, args["query"] as String?, (args["limit"] as Number?)?.toInt() ?: 50, args["text"] as String?).map(RequestSummary::of))
        },
        tool(
            "get_request",
            "Get one captured request with headers and decoded bodies, as the app received them (after rules).",
            mapOf(
                "id" to mapOf("type" to "integer"),
                "maxBodyChars" to mapOf("type" to "integer", "minimum" to 0, "description" to "Cut bodies to this length, default $DEFAULT_BODY_CHARS"),
            ),
            required = listOf("id"), readOnly = true,
        ) { args ->
            val id = (args.getValue("id") as Number).toLong()
            val entry = requireNotNull(interception.traffic.get(id)) { "Request $id is not in the log" }
            val max = (args["maxBodyChars"] as Number?)?.toInt() ?: DEFAULT_BODY_CHARS
            val details = RequestDetails.of(entry)
            fun cut(body: BodyDto?) =
                if ((body?.text?.length ?: 0) > max) body!!.copy(text = body.text!!.take(max), truncated = true) else body
            json(details.copy(requestBody = cut(details.requestBody), responseBody = cut(details.responseBody)))
        },
        tool("clear_requests", "Clear the log of captured requests.", SERIAL, idempotent = true) { args ->
            interception.traffic.clear((args["serial"] as String?)?.let { serial(args) })
            text("Cleared")
        },
        tool("list_rules", "List substitution rules in the order they are tried (the first match wins) with hit counters.", readOnly = true) {
            json(interception.rules.all().map { RuleDto(it, interception.rules.hits(it.id)) })
        },
        tool(
            "set_rule",
            "Create a response substitution rule, or replace the one with the given id. A new rule takes precedence over older ones. " +
                "Mode MOCK answers without contacting the server; mode MODIFY changes the server's real response. Examples: " +
                "{\"url\":\"api.example.com/v1/user\",\"body\":\"{\\\"name\\\":\\\"Test\\\"}\"}; " +
                "{\"url\":\"*/v1/items*\",\"mode\":\"MODIFY\",\"jsonSet\":{\"items[*].price\":0,\"items[0].title\":\"Hello\"}}; " +
                "{\"url\":\"/login\",\"method\":\"POST\",\"status\":500,\"delayMs\":3000}.",
            RULE, required = listOf("url"), idempotent = true,
        ) { args ->
            val rule = try {
                strict.convertValue(args, MockRule::class.java)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid rule: ${e.message?.lineSequence()?.first()}", e)
            }
            require(rule.id.isEmpty() || interception.rules.get(rule.id) != null) { "There is no rule ${rule.id}; omit id to create one" }
            json(interception.rules.save(rule))
        },
        tool("delete_rule", "Delete a substitution rule.", mapOf("id" to string("Rule id")), required = listOf("id"), destructive = true) { args ->
            require(interception.rules.delete(args.getValue("id") as String)) { "There is no rule ${args["id"]}" }
            text("Deleted")
        },
        tool(
            "list_apps", "List installed app packages.",
            SERIAL + mapOf("includeSystem" to mapOf("type" to "boolean", "description" to "Also list preinstalled apps, default false")), readOnly = true,
        ) { args -> json(apps.installedApps(serial(args), args["includeSystem"] == true)) },
        tool(
            "restart_app", "Force-stop and launch an app so that it requests its data again.",
            SERIAL + mapOf("package" to string("Package name, e.g. com.example.app")), required = listOf("package"), idempotent = true,
        ) { args ->
            apps.restart(serial(args), args.getValue("package") as String)
            text("Restarted")
        },
        tool("screenshot", "Take a PNG screenshot of the device.", SERIAL, readOnly = true) { args ->
            val png = Base64.getEncoder().encodeToString(adb.screenshot(serial(args)))
            CallToolResult.builder().addContent(ImageContent.builder(png, "image/png").build()).build()
        },
    )

    private fun tool(
        name: String,
        description: String,
        properties: Map<String, Any> = emptyMap(),
        required: List<String> = emptyList(),
        readOnly: Boolean = false,
        destructive: Boolean = false,
        idempotent: Boolean = readOnly,
        handler: (Map<String, Any?>) -> CallToolResult,
    ): SyncToolSpecification {
        val schema = mapOf("type" to "object", "properties" to properties, "required" to required, "additionalProperties" to false)
        val annotations = ToolAnnotations.builder().readOnlyHint(readOnly).destructiveHint(destructive).idempotentHint(idempotent).openWorldHint(false).build()
        return SyncToolSpecification.builder()
            .tool(Tool.builder(name, schema).description(description).annotations(annotations).build())
            .callHandler { _, request ->
                try {
                    handler(request.arguments().orEmpty())
                } catch (e: Exception) {
                    // the model has to see what went wrong
                    log.debug("{} failed", name, e)
                    CallToolResult.builder().addTextContent(e.message ?: e.javaClass.simpleName).isError(true).build()
                }
            }
            .build()
    }

    /** The device from the arguments, or the only one that is online. */
    private fun serial(args: Map<String, Any?>): String {
        (args["serial"] as String?)?.let {
            require(DeviceSessionManager.SERIAL_PATTERN.matches(it)) { "Invalid device serial" }
            return it
        }
        val online = adb.devices().filter { it.state == "device" }.map { it.serial }
        require(online.size == 1) { if (online.isEmpty()) "No device is connected" else "Several devices are connected, pass serial: ${online.joinToString()}" }
        return online.single()
    }

    private fun json(value: Any): CallToolResult = text(mapper.writeValueAsString(value))
    private fun text(value: String): CallToolResult = CallToolResult.builder().addTextContent(value).build()

    private companion object {
        const val DEFAULT_BODY_CHARS = 20_000

        fun string(description: String) = mapOf("type" to "string", "description" to description)

        val SERIAL = mapOf<String, Any>("serial" to string("Device serial from list_devices; may be omitted if exactly one device is connected"))

        val RULE = mapOf<String, Any>(
            "id" to string("Existing rule to replace; omit to create a new one"),
            "name" to string("Human-readable name"),
            "enabled" to mapOf("type" to "boolean", "description" to "Default true"),
            "serial" to string("Apply only to this device; default: all devices"),
            "method" to string("HTTP method; default: any"),
            "url" to string("Matched against the full URL with the query. Plain text = substring; with * = glob for the whole URL; \"regex:...\" = regular expression"),
            "mode" to mapOf("type" to "string", "enum" to listOf("MOCK", "MODIFY"), "description" to "Default MOCK"),
            "status" to mapOf("type" to "integer", "minimum" to 200, "maximum" to 599, "description" to "Default: 200 for MOCK, the server's for MODIFY"),
            "headers" to mapOf("type" to "object", "additionalProperties" to mapOf("type" to "string"), "description" to "Response headers to set"),
            "body" to string("Whole response body as text"),
            "bodyBase64" to string("Whole response body as Base64, for binary data"),
            "jsonSet" to mapOf(
                "type" to "object",
                "description" to "JSON path -> new value (any JSON), applied to the body. Paths: user.name, items[0].title, items[*].price, [\"key.with.dots\"]",
            ),
            "replace" to mapOf(
                "type" to "array", "description" to "Text replacements in the body, applied before jsonSet",
                "items" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("find" to mapOf("type" to "string"), "replace" to mapOf("type" to "string"), "regex" to mapOf("type" to "boolean")),
                    "required" to listOf("find"), "additionalProperties" to false,
                ),
            ),
            "delayMs" to mapOf("type" to "integer", "minimum" to 0, "maximum" to 120_000, "description" to "Delay before the response"),
        )
    }
}
