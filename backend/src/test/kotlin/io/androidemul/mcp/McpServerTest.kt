package io.androidemul.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.McpSyncClient
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest
import io.modelcontextprotocol.spec.McpSchema.CallToolResult
import io.modelcontextprotocol.spec.McpSchema.ImageContent
import io.modelcontextprotocol.spec.McpSchema.TextContent
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A real MCP client against the whole application; adb is a script that remembers the device settings. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisabledOnOs(OS.WINDOWS)
class McpServerTest {
    @LocalServerPort var port = 0
    private val mapper = jacksonObjectMapper()

    private fun <T> withClient(action: (McpSyncClient) -> T): T {
        val client = McpClient.sync(HttpClientStreamableHttpTransport.builder("http://localhost:$port").build()).build()
        return client.use {
            it.initialize()
            action(it)
        }
    }

    private fun McpSyncClient.call(tool: String, vararg args: Pair<String, Any>): CallToolResult =
        callTool(CallToolRequest.builder(tool).arguments(mapOf(*args)).build())

    private fun CallToolResult.text() = (content().single() as TextContent).text()
    private fun CallToolResult.json(): JsonNode = text().let { check(isError != true) { it }; mapper.readTree(it) }

    @Test
    fun `substitutes a response end to end`() = withClient { mcp ->
        assertContains(mcp.listTools().tools().map { it.name() }, "set_rule")

        Files.writeString(dir.resolve("proxy"), "10.1.1.1:3128")
        val status = mcp.call("start_interception").json()
        assertTrue(status["active"].booleanValue())
        assertTrue(status["systemCertificate"].booleanValue())
        val proxyPort = status["proxyPort"].intValue()
        assertEquals("127.0.0.1:$proxyPort", Files.readString(dir.resolve("proxy")).trim())
        assertContains(Files.readString(dir.resolve("reverse")), "tcp:$proxyPort tcp:$proxyPort")

        val rule = mcp.call("set_rule", "url" to "http://api.invalid/user", "body" to "{\"name\":\"a\"}", "jsonSet" to mapOf("name" to "b", "tags" to listOf(1, null))).json()
        val app = HttpClient.newBuilder().proxy(ProxySelector.of(InetSocketAddress("127.0.0.1", proxyPort))).build()
        val response = app.send(HttpRequest.newBuilder(URI("http://api.invalid/user")).build(), HttpResponse.BodyHandlers.ofString())
        assertEquals("""{"name":"b","tags":[1,null]}""", response.body())

        assertEquals("/user", mcp.call("traffic_summary").json().single()["path"].textValue())
        val request = mcp.call("list_requests", "query" to "api.invalid").json().single()
        assertEquals(rule["id"], request["ruleId"])
        assertEquals(response.body(), mcp.call("get_request", "id" to request["id"].intValue()).json()["responseBody"]["text"].textValue())
        assertEquals(1, mcp.call("list_rules").json().single()["hits"].intValue())
        assertEquals("Deleted", mcp.call("delete_rule", "id" to rule["id"].textValue()).text())

        assertEquals("image/png", (mcp.call("screenshot").content().single() as ImageContent).mimeType())
        assertEquals(false, mcp.call("stop_interception").json()["active"].booleanValue())
        assertEquals("10.1.1.1:3128", Files.readString(dir.resolve("proxy")).trim())
        assertEquals("", Files.readString(dir.resolve("reverse")).trim())
    }

    @Test
    fun `errors are readable`() = withClient { mcp ->
        for ((result, message) in listOf(
            mcp.call("set_rule", "url" to "regex:(") to "Invalid regular expression",
            mcp.call("set_rule", "url" to "x", "id" to "nope") to "no rule nope",
            mcp.call("get_request", "id" to 999_999) to "not in the log",
            mcp.call("restart_app", "package" to "a; reboot") to "Invalid package",
        )) {
            assertEquals(true, result.isError)
            assertContains(result.text(), message)
        }
    }

    @Test
    fun `web pages from other sites are refused`() {
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""
        fun status(origin: String) = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI("http://localhost:$port/mcp")).header("Origin", origin).header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.discarding(),
        ).statusCode()
        assertEquals(403, status("https://evil.example"))
        assertEquals(200, status("http://localhost:6274"))
    }

    companion object {
        private val dir: Path = Files.createTempDirectory("fake-adb")

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            val adb = dir.resolve("fake-adb.sh")
            Files.writeString(
                adb,
                """
                #!/bin/sh
                cd "$dir"
                touch proxy reverse
                case "$*" in
                  "devices -l") printf 'List of devices attached\nemulator-5554 device model:Test\n' ;;
                  *"id -u") echo 0 ;;
                  *"getprop sys.boot_completed") echo 1 ;;
                  *"push "*) ;;
                  *"sh /data/local/tmp/android-emul-web-ca.sh"*) echo OK ;;
                  *"settings get global http_proxy") cat proxy ;;
                  *"settings put global http_proxy "*) echo "${'$'}{*##* }" > proxy ;;
                  *"reverse --list") cat reverse ;;
                  *"reverse --remove"*) : > reverse ;;
                  *" reverse tcp:"*) echo "host-1 ${'$'}4 ${'$'}5" > reverse ;;
                  *"screencap -p") printf '\211PNG\r\n\032\nxxxx' ;;
                esac
                """.trimIndent().replace("\"$*\"", "\"${'$'}*\""),
            )
            adb.toFile().setExecutable(true)
            registry.add("emulator.adb.path") { adb.toString() }
            registry.add("interception.data-dir") { dir.resolve("data").toString() }
            registry.add("interception.base-port") { "18888" }
        }
    }
}
