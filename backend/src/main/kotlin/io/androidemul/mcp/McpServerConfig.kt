package io.androidemul.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.server.McpStatelessSyncServer
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport
import io.modelcontextprotocol.spec.McpSchema
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.web.servlet.ServletRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** MCP server at POST /mcp (Streamable HTTP, stateless). */
@Configuration
class McpServerConfig {
    @Bean
    fun mcpTransport(@Value("\${app.allowed-origins:*}") allowedOrigins: List<String>): HttpServletStatelessServerTransport =
        HttpServletStatelessServerTransport.builder()
            .jsonMapper(JacksonMcpJsonMapper(ObjectMapper()))
            .messageEndpoint(ENDPOINT)
            // MCP clients send no Origin. A web page does: only local ones and those listed explicitly may drive the device.
            .httpHeaderValidator(
                DefaultServerTransportSecurityValidator.builder()
                    .allowedOrigins(listOf("http://localhost:*", "http://127.0.0.1:*") + allowedOrigins.filter { '*' !in it })
                    .build(),
            )
            .build()

    @Bean
    fun mcpServlet(transport: HttpServletStatelessServerTransport) = ServletRegistrationBean(transport, ENDPOINT).apply { setName("mcp") }

    @Bean(destroyMethod = "close")
    fun mcpServer(transport: HttpServletStatelessServerTransport, tools: McpTools): McpStatelessSyncServer =
        McpServer.sync(transport)
            .serverInfo("android-emul-web", "0.1.0")
            .instructions(
                "Intercepts HTTP(S) traffic of apps on an Android emulator/device and substitutes API responses, like Charles Proxy. " +
                    "Typical flow: start_interception, restart_app, traffic_summary or list_requests to find the API call, get_request to see the real response, " +
                    "set_rule to substitute it, restart_app (or repeat the action in the app), screenshot to check the screen.",
            )
            .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
            .tools(tools.specifications())
            .build()

    companion object {
        const val ENDPOINT = "/mcp"
    }
}
