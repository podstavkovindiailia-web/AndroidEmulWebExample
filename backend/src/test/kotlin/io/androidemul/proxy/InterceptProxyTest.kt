package io.androidemul.proxy

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The real proxy between a JDK client ("the app") and local HTTP / HTTPS servers. */
class InterceptProxyTest {
    @TempDir lateinit var dir: Path
    private val mapper = jacksonObjectMapper()
    private lateinit var ca: CertificateAuthority
    private lateinit var rules: RuleStore
    private lateinit var traffic: TrafficLog
    private lateinit var proxy: InterceptProxy
    private lateinit var http: HttpServer
    private lateinit var https: HttpsServer
    private val received = CopyOnWriteArrayList<Pair<HttpExchange, String>>()

    @BeforeEach
    fun setUp() {
        System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host")
        ca = CertificateAuthority(dir.resolve("proxy"))
        val serverCa = CertificateAuthority(dir.resolve("server"))
        http = HttpServer.create(InetSocketAddress(LOCALHOST, 0), 0).also(::configure)
        https = HttpsServer.create(InetSocketAddress(LOCALHOST, 0), 0).also {
            it.httpsConfigurator = HttpsConfigurator(serverCa.serverContext("localhost"))
            configure(it)
        }
        rules = RuleStore(dir.resolve("rules.json"), mapper)
        traffic = TrafficLog(100)
        val upstreamTls = trusting(serverCa)
        val client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).sslContext(upstreamTls).build()
        proxy = InterceptProxy("emulator-5554", ServerSocket(0, 50, LOCALHOST), ca, rules, traffic, client, upstreamTls, "127.0.0.1", mapper).start()
    }

    @AfterEach
    fun tearDown() {
        proxy.close()
        http.stop(0)
        https.stop(0)
    }

    private fun configure(server: HttpServer) {
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.createContext("/") { ex ->
            received += ex to String(ex.requestBody.readAllBytes())
            var body = """{"name":"real","items":[{"price":10},{"price":20}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.responseHeaders.add("ETag", "\"1\"")
            if (ex.requestURI.path == "/gzip") {
                body = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(body) } }.toByteArray()
                ex.responseHeaders.add("Content-Encoding", "gzip")
            }
            ex.sendResponseHeaders(if (ex.requestURI.path == "/missing") 404 else 200, if (ex.requestURI.path == "/chunked") 0 else body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
    }

    private fun trusting(authority: CertificateAuthority): SSLContext {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null); setCertificateEntry("ca", authority.certificate) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
    }

    private fun app(trusted: CertificateAuthority = ca): HttpClient =
        HttpClient.newBuilder().proxy(ProxySelector.of(InetSocketAddress(LOCALHOST, proxy.port))).sslContext(trusting(trusted)).build()

    private fun get(url: String, client: HttpClient = app(), vararg headers: String): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI(url))
        if (headers.isNotEmpty()) builder.headers(*headers)
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private val httpUrl get() = "http://localhost:${http.address.port}"
    private val httpsUrl get() = "https://localhost:${https.address.port}"

    @Test
    fun `passes traffic through and logs it`() {
        val client = app()
        for (base in listOf(httpUrl, httpsUrl)) {
            val request = HttpRequest.newBuilder(URI("$base/login?a=1")).POST(HttpRequest.BodyPublishers.ofString("привет")).build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, response.statusCode())
            assertContains(response.body(), "real")
            assertEquals("привет", received.last().second)
            val entry = latest()
            assertEquals("$base/login?a=1", entry.url)
            assertEquals("привет", entry.requestBody?.text())
            assertEquals(response.body(), entry.responseBody?.text())
            assertEquals(200, entry.status)
            assertNull(entry.ruleId)
        }
        assertEquals(404, get("$httpsUrl/missing").statusCode())
        assertContains(get("$httpsUrl/chunked").body(), "real")
        assertContains(get("$httpUrl/chunked").body(), "real")
        // characters that are not valid in a java.net.URI
        assertContains(raw("GET $httpUrl/q?x={a|b}%zz HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"), "200 OK")
        assertEquals("x=%7Ba%7Cb%7D%25zz", received.last().first.requestURI.rawQuery)
    }

    @Test
    fun `mock answers without the server`() {
        val rule = rules.save(MockRule(url = "localhost:*/v1/user*", status = 201, body = """{"name":"Тест"}""", headers = mapOf("X-Mock" to "1")))
        val response = get("$httpsUrl/v1/user?id=1")
        assertEquals(201, response.statusCode())
        assertEquals("""{"name":"Тест"}""", response.body())
        assertEquals("application/json; charset=utf-8", response.headers().firstValue("Content-Type").get())
        assertEquals("1", response.headers().firstValue("X-Mock").get())
        assertEquals(0, received.size)
        assertEquals(rule.id, latest("v1/user").ruleId)
        assertEquals(1, rules.hits(rule.id))

        rules.save(rule.copy(enabled = false))
        assertContains(get("$httpsUrl/v1/user?id=1").body(), "real")
    }

    @Test
    fun `mock works when the host does not exist`() {
        rules.save(MockRule(url = "no-such-host.invalid", body = "ok"))
        assertEquals("ok", get("https://no-such-host.invalid/x").body())
        assertEquals(502, get("http://other-host.invalid/x").statusCode())
        assertNotNull(latest("other-host").error)
    }

    @Test
    fun `modify changes the real response`() {
        rules.save(MockRule(url = "/gzip", mode = RuleMode.MODIFY, jsonSet = mapOf("items[*].price" to mapper.readTree("0")), replace = listOf(TextReplacement("real", "fake"))))
        val response = get("$httpsUrl/gzip", app(), "Accept-Encoding", "gzip, br", "If-None-Match", "\"1\"")
        assertEquals("""{"name":"fake","items":[{"price":0},{"price":0}]}""", response.body())
        assertNull(response.headers().firstValue("Content-Encoding").orElse(null))
        assertNull(response.headers().firstValue("ETag").orElse(null))
        val headers = received.single().first.requestHeaders
        assertEquals("gzip", headers.getFirst("Accept-Encoding"))
        assertNull(headers.getFirst("If-None-Match"))
    }

    @Test
    fun `a rule that does not fit leaves the response alone`() {
        rules.save(MockRule(url = "/x", mode = RuleMode.MODIFY, status = 500, jsonSet = mapOf("name.first" to mapper.readTree("1"))))
        val response = get("$httpUrl/x")
        assertEquals(200, response.statusCode())
        assertContains(response.body(), "real")
        assertContains(latest().error!!, "was not applied")
    }

    @Test
    fun `an app that does not trust the CA keeps working`() {
        val pinned = app(CertificateAuthority(dir.resolve("server")))
        // the JDK client hangs up without a TLS alert, so one failure is not enough
        repeat(2) { assertFailsWith<java.io.IOException> { get("$httpsUrl/x", pinned) } }
        // the server context is asynchronous to the client's failure
        waitFor { proxy.rejectedHosts() == listOf("localhost") }
        assertContains(get("$httpsUrl/x", pinned).body(), "real")
        assertEquals(TrafficKind.TUNNEL, latest().kind)
        proxy.forgetRejectedHosts()
        assertContains(get("$httpsUrl/x").body(), "real")
        assertEquals(TrafficKind.HTTP, latest().kind)
    }

    @Test
    fun `10_0_2_2 is the host machine`() {
        assertContains(get("http://10.0.2.2:${http.address.port}/x").body(), "real")
        assertEquals("10.0.2.2:${http.address.port}", received.single().first.requestHeaders.getFirst("Host"))
    }

    @Test
    fun `websocket is piped`() {
        ServerSocket(0, 1, LOCALHOST).use { server ->
            thread(isDaemon = true) {
                server.accept().use { s ->
                    val input = s.getInputStream().buffered()
                    val head = HttpWire.readRequestHead(input)!!
                    s.getOutputStream().write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: ${head.headers.first("Upgrade")}\r\nConnection: Upgrade\r\n\r\n".toByteArray())
                    s.getOutputStream().write(input.readNBytes(4))
                }
            }
            Socket(LOCALHOST, proxy.port).use { s ->
                val input = s.getInputStream().buffered()
                s.getOutputStream().write("CONNECT localhost:${server.localPort} HTTP/1.1\r\n\r\n".toByteArray())
                assertEquals("HTTP/1.1 200 Connection established", HttpWire.readLine(input))
                HttpWire.readLine(input)
                s.getOutputStream().write("GET /ws HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\nping".toByteArray())
                assertContains(HttpWire.readLine(input)!!, "101")
                assertEquals("websocket", HttpWire.readHeaders(input).first("Upgrade"))
                assertEquals("ping", String(input.readAllBytes()))
            }
        }
        assertEquals(101, latest().status)
    }

    /** The app gets the last byte a moment before the log entry is completed. A tunnel is complete only when it is closed. */
    private fun latest(query: String? = null): TrafficEntry {
        val entry = traffic.find(null, query, 1).single()
        if (entry.kind == TrafficKind.HTTP) waitFor { entry.durationMs != null }
        return entry
    }

    private fun raw(request: String): String = Socket(LOCALHOST, proxy.port).use {
        it.getOutputStream().write(request.toByteArray())
        String(it.getInputStream().readAllBytes())
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timeout" }
            Thread.sleep(20)
        }
    }

    private companion object {
        val LOCALHOST: InetAddress = InetAddress.getByName("127.0.0.1")
    }
}
