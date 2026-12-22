package io.androidemul.proxy

import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

/**
 * HTTP(S) proxy of one device, like Charles: it opens TLS with certificates of [ca], logs every request and applies
 * the rules of [rules] to the responses.
 *
 * To the app it speaks HTTP/1.1; real servers are called through the JDK HttpClient (HTTP/2 when available).
 * If an app does not accept our certificate (pinning, the CA is not trusted), its host is tunnelled untouched for a while,
 * so the app keeps working and the log explains why the traffic is not readable.
 */
class InterceptProxy(
    val serial: String,
    private val server: ServerSocket,
    private val ca: CertificateAuthority,
    private val rules: RuleStore,
    private val traffic: TrafficLog,
    private val client: HttpClient,
    private val upstreamTls: SSLContext,
    private val hostAddress: String,
    private val mapper: ObjectMapper,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger("InterceptProxy[$serial]")
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val rejected = ConcurrentHashMap<String, Instant>()

    /** Hosts whose last TLS handshake was dropped without an explanation. */
    private val dropped = ConcurrentHashMap<String, Int>()

    val port: Int get() = server.localPort

    /** Hosts whose TLS is currently passed through because the app refused our certificate. */
    fun rejectedHosts(): List<String> = rejected.filterValues { it.isAfter(Instant.now()) }.keys.sorted()

    fun forgetRejectedHosts() = rejected.clear()

    fun start(): InterceptProxy {
        Thread.ofVirtual().name("proxy-$serial").start {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    if (!server.isClosed) log.warn("accept failed: {}", e.message)
                    continue
                }
                connections += socket
                Thread.ofVirtual().name("proxy-$serial-conn").start {
                    try {
                        socket.use(::serve)
                    } catch (e: IOException) {
                        log.debug("Connection failed: {}", e.message)
                    } catch (e: Exception) {
                        log.warn("Connection failed", e)
                    } finally {
                        connections -= socket
                    }
                }
            }
        }
        return this
    }

    override fun close() {
        runCatching { server.close() }
        connections.forEach { runCatching { it.close() } }
    }

    // ------------------------------------------------------------------ connection

    private fun serve(socket: Socket) {
        socket.tcpNoDelay = true
        socket.soTimeout = IDLE_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val out = BufferedOutputStream(socket.getOutputStream())
        while (true) {
            val head = HttpWire.readRequestHead(input) ?: return
            if (head.method == "CONNECT") {
                val (host, port) = splitAuthority(head.target, 443)
                out.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                out.flush()
                serveTunnel(socket, input, out, host, port)
                return
            }
            if (!head.target.startsWith("http://", ignoreCase = true)) {
                respondText(out, 400, "This is an HTTP proxy: expected an absolute URL")
                return
            }
            if (!exchange(head, URI(sanitize(head.target)), socket, input, out)) return
        }
    }

    private fun serveTunnel(socket: Socket, input: BufferedInputStream, out: OutputStream, host: String, port: Int) {
        // look at the first byte: TLS, plain HTTP (ws://) or something else
        socket.soTimeout = FIRST_BYTE_TIMEOUT_MS
        input.mark(1)
        val first = try {
            input.read()
        } catch (_: SocketTimeoutException) {
            SERVER_SPEAKS_FIRST
        }
        if (first == -1) return
        if (first != SERVER_SPEAKS_FIRST) input.reset()
        socket.soTimeout = IDLE_TIMEOUT_MS

        val isRejected = rejected[host]?.isAfter(Instant.now()) == true
        when {
            first == TLS_HANDSHAKE && !isRejected -> serveTls(socket, input, host, port)
            first in 'A'.code..'Z'.code -> serveRequests(socket, input, out, "http", host, port)
            else -> tunnel(socket, input, out, host, port, if (isRejected) "The app does not trust the interception certificate (see interception status)" else null)
        }
    }

    private fun serveTls(socket: Socket, input: BufferedInputStream, host: String, port: Int) {
        // what is already buffered has to be handed over to the TLS layer
        val consumed = ByteArray(input.available().coerceAtMost(64 * 1024)).let { input.readNBytes(it, 0, it.size).let { n -> it.copyOf(n) } }
        val tls = ca.serverContext(host).socketFactory.createSocket(socket, ByteArrayInputStream(consumed), true) as SSLSocket
        tls.sslParameters = tls.sslParameters.apply { applicationProtocols = arrayOf("http/1.1") }
        try {
            tls.startHandshake()
        } catch (e: IOException) {
            log.debug("TLS with the app for {} failed: {}", host, e.toString())
            // An alert is a clear refusal. A silent disconnect may be a cancelled request: believe it the second time.
            val refused = e is SSLException && e.message?.contains("fatal alert") == true
            if (refused || dropped.merge(host, 1, Int::plus)!! >= 2) {
                dropped.remove(host)
                rejected[host] = Instant.now().plus(REJECTED_TTL)
                log.info("{} is not intercepted: {}", host, e.message)
                record(TrafficKind.TUNNEL, "CONNECT", url("https", host, port, "/")) {
                    it.error = "The app refused the interception certificate: ${e.message}. The host is passed through untouched for ${REJECTED_TTL.toMinutes()} min"
                }
            }
            return
        }
        dropped.remove(host)
        tls.use { serveRequests(it, BufferedInputStream(it.inputStream), BufferedOutputStream(it.outputStream), "https", host, port) }
    }

    private fun serveRequests(socket: Socket, input: InputStream, out: OutputStream, scheme: String, host: String, port: Int) {
        while (true) {
            val head = HttpWire.readRequestHead(input) ?: return
            // an app that resolves names itself connects to an IP: the Host header tells more
            val authority = head.headers.first("Host")?.takeIf { CertificateAuthority.isIpLiteral(host) && it.isNotBlank() }
            val (h, p) = if (authority != null) splitAuthority(authority, port) else host to port
            if (!exchange(head, URI(sanitize(url(scheme, h, p, head.target))), socket, input, out)) return
        }
    }

    // ------------------------------------------------------------------ one request

    /** @return false if the connection must be closed */
    private fun exchange(head: RequestHead, uri: URI, socket: Socket, input: InputStream, out: OutputStream): Boolean {
        if (head.headers.first("Upgrade")?.equals("websocket", ignoreCase = true) == true) {
            webSocket(head, uri, socket, input, out)
            return false
        }
        if (head.headers.first("Expect")?.equals("100-continue", ignoreCase = true) == true) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
            out.flush()
        }
        val body = HttpWire.readBody(input, head.headers)
        val url = uri.toString()
        val entry = TrafficEntry(
            traffic.nextId(), serial, TrafficKind.HTTP, head.method, url, head.headers,
            if (body.isEmpty()) null else CapturedBody.of(body, head.headers),
        )
        traffic.add(entry)
        val keepAlive = head.version == "HTTP/1.1" && head.headers.first("Connection")?.contains("close", ignoreCase = true) != true
        val writer = ResponseWriter(out, head, entry, keepAlive)
        try {
            val rule = rules.find(serial, head.method, url)
            if (rule != null) {
                rules.hit(rule.id)
                entry.ruleId = rule.id
                entry.ruleName = rule.name
                if (rule.delayMs > 0) Thread.sleep(rule.delayMs)
            }
            when {
                rule?.mode == RuleMode.MOCK -> mock(rule, writer)
                else -> forward(head, uri, body, rule, writer)
            }
        } catch (e: Exception) {
            entry.error = describe(e)
            if (writer.started) throw if (e is IOException) e else IOException(e)
            writer.write(502, listOf(Header("Content-Type", "text/plain; charset=utf-8")), "Proxy error: ${entry.error}".toByteArray())
        } finally {
            entry.finish()
            traffic.trim()
        }
        return keepAlive
    }

    private fun mock(rule: MockRule, writer: ResponseWriter) {
        val body = rule.applyToBody(ByteArray(0), mapper)
        val headers = if (rule.headers.keys.any { it.equals("Content-Type", ignoreCase = true) } || body.isEmpty()) emptyList()
        else listOf(Header("Content-Type", guessContentType(body)))
        writer.write(rule.status ?: 200, merge(headers, rule.headers), body)
    }

    private fun forward(head: RequestHead, uri: URI, body: ByteArray, rule: MockRule?, writer: ResponseWriter) {
        val response = client.send(upstreamRequest(head, uri, body, modify = rule != null), HttpResponse.BodyHandlers.ofInputStream())
        val headers = response.headers().map().flatMap { (name, values) -> values.map { Header(name, it) } }
            .filter { !it.name.startsWith(":") }.withoutHopByHop()
        response.body().use { stream ->
            if (rule == null) {
                writer.stream(response.statusCode(), headers, stream)
                return
            }
            val original = stream.readNBytes(HttpWire.MAX_BODY)
            val status = rule.status ?: response.statusCode()
            try {
                val decoded = HttpWire.decode(original, headers.first("Content-Encoding"))
                    ?: throw IllegalStateException("Unknown Content-Encoding ${headers.first("Content-Encoding")}")
                val changed = rule.applyToBody(decoded, mapper)
                // validators and digests describe the original body
                val kept = headers.without("Content-Encoding", "ETag", "Last-Modified", "Content-MD5", "Digest")
                writer.write(status, merge(kept, rule.headers), changed)
            } catch (e: IllegalStateException) {
                writer.entry.error = "Rule '${rule.name}' was not applied: ${e.message}"
                writer.write(response.statusCode(), headers, original)
            }
        }
    }

    private fun upstreamRequest(head: RequestHead, uri: URI, body: ByteArray, modify: Boolean): HttpRequest {
        val target = if (uri.host == EMULATOR_HOST_ALIAS && serial.startsWith("emulator-")) {
            URI(uri.toString().replaceFirst(EMULATOR_HOST_ALIAS, hostAddress))
        } else uri
        val builder = HttpRequest.newBuilder(target)
            // no h2c upgrade attempts on plain HTTP
            .version(if (uri.scheme == "https") HttpClient.Version.HTTP_2 else HttpClient.Version.HTTP_1_1)
            .timeout(UPSTREAM_TIMEOUT)
            .method(head.method, if (body.isEmpty() && head.method !in BODY_METHODS) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body))
        var headers = head.headers.withoutHopByHop().without("Host", "Content-Length", "Expect", "Accept-Encoding")
        // a modified response needs the full body, not "304 Not Modified"
        if (modify) headers = headers.without("If-None-Match", "If-Modified-Since", "If-Range", "Range")
        for (h in headers) builder.header(h.name, h.value)
        // only encodings that can be decoded for the log and for the rules
        builder.header("Accept-Encoding", if (head.headers.first("Accept-Encoding")?.contains("gzip") == true) "gzip" else "identity")
        val host = head.headers.first("Host")
        if (host != null && host != target.rawAuthority) builder.header("Host", host)
        return builder.build()
    }

    /** Writes one response to the app and keeps a copy for the log. */
    private inner class ResponseWriter(private val out: OutputStream, private val request: RequestHead, val entry: TrafficEntry, private val keepAlive: Boolean) {
        var started = false
            private set

        fun write(status: Int, headers: List<Header>, body: ByteArray) {
            val bodyAllowed = status >= 200 && status != 204 && status != 304
            val payload = if (bodyAllowed) body else ByteArray(0)
            head(status, headers.without("Content-Length") + if (bodyAllowed) listOf(Header("Content-Length", payload.size.toString())) else emptyList())
            entry.responseBody = CapturedBody.of(payload, headers)
            if (request.method != "HEAD") out.write(payload)
            out.flush()
        }

        fun stream(status: Int, headers: List<Header>, body: InputStream) {
            val noBody = request.method == "HEAD" || status == 204 || status == 304
            val chunked = !noBody && headers.first("Content-Length") == null && request.version == "HTTP/1.1"
            head(status, headers + if (chunked) listOf(Header("Transfer-Encoding", "chunked")) else emptyList())
            if (noBody) {
                out.flush()
                return
            }
            val target = if (chunked) ChunkedOutput(out) else out
            val copy = ByteArrayOutputStream()
            var size = 0L
            val buffer = ByteArray(16 * 1024)
            try {
                while (true) {
                    val n = body.read(buffer)
                    if (n < 0) break
                    if (copy.size() < TrafficLog.MAX_BODY) copy.write(buffer, 0, minOf(n, TrafficLog.MAX_BODY - copy.size()))
                    size += n
                    target.write(buffer, 0, n)
                    target.flush() // server-sent events, long polling
                }
                (target as? ChunkedOutput)?.finish()
                out.flush()
            } finally {
                entry.responseBody = CapturedBody(copy.toByteArray(), size, headers)
            }
        }

        private fun head(status: Int, headers: List<Header>) {
            started = true
            val all = headers.withoutConnection() + Header("Connection", if (keepAlive) "keep-alive" else "close")
            entry.status = status
            entry.responseHeaders = headers
            HttpWire.writeHead(out, "HTTP/1.1 $status ${HttpStatus.resolve(status)?.reasonPhrase.orEmpty()}", all)
        }
    }

    // ------------------------------------------------------------------ WebSocket and opaque tunnels

    private fun webSocket(head: RequestHead, uri: URI, socket: Socket, input: InputStream, out: OutputStream) {
        val secure = uri.scheme == "https"
        val port = if (uri.port > 0) uri.port else if (secure) 443 else 80
        record(TrafficKind.WEBSOCKET, head.method, uri.toString(), head.headers) { entry ->
            connect(uri.host, port).use { raw ->
                val upstream = if (secure) {
                    (upstreamTls.socketFactory.createSocket(raw, uri.host, port, true) as SSLSocket).apply {
                        sslParameters = sslParameters.apply {
                            endpointIdentificationAlgorithm = "HTTPS"
                            if (!CertificateAuthority.isIpLiteral(uri.host)) serverNames = listOf(SNIHostName(uri.host))
                        }
                        startHandshake()
                    }
                } else raw
                val target = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
                val upstreamOut = upstream.getOutputStream()
                HttpWire.writeHead(upstreamOut, "${head.method} $target HTTP/1.1", head.headers.without("Proxy-Connection", "Proxy-Authorization"))
                upstreamOut.flush()
                val upstreamIn = BufferedInputStream(upstream.getInputStream())
                val statusLine = HttpWire.readLine(upstreamIn) ?: throw IOException("The server closed the connection")
                val responseHeaders = HttpWire.readHeaders(upstreamIn)
                entry.status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                entry.responseHeaders = responseHeaders
                HttpWire.writeHead(out, statusLine, responseHeaders)
                out.flush()
                pipe(socket, input, out, upstream, upstreamIn, upstreamOut)
            }
        }
    }

    private fun tunnel(socket: Socket, input: InputStream, out: OutputStream, host: String, port: Int, note: String?) {
        record(TrafficKind.TUNNEL, "CONNECT", url("https", host, port, "/")) { entry ->
            entry.error = note
            connect(host, port).use { pipe(socket, input, out, it, it.getInputStream(), it.getOutputStream()) }
        }
    }

    /** Copies both directions until either side is done. */
    private fun pipe(a: Socket, aIn: InputStream, aOut: OutputStream, b: Socket, bIn: InputStream, bOut: OutputStream) {
        a.soTimeout = 0
        b.soTimeout = 0
        val upload = Thread.ofVirtual().start {
            runCatching { copy(aIn, bOut) }
            // half-close: the server may still be answering
            runCatching { b.shutdownOutput() }.onFailure { runCatching { b.close() } }
        }
        runCatching { copy(bIn, aOut) }
        runCatching { a.close() }
        upload.join()
    }

    private fun copy(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = from.read(buffer)
            if (n < 0) return
            to.write(buffer, 0, n)
            to.flush()
        }
    }

    private fun connect(host: String, port: Int): Socket = Socket().apply {
        tcpNoDelay = true
        val address = if (host == EMULATOR_HOST_ALIAS && serial.startsWith("emulator-")) hostAddress else host
        connect(InetSocketAddress(InetAddress.getByName(address), port), CONNECT_TIMEOUT_MS)
    }

    private fun record(kind: TrafficKind, method: String, url: String, headers: List<Header> = emptyList(), action: (TrafficEntry) -> Unit) {
        val entry = TrafficEntry(traffic.nextId(), serial, kind, method, url, headers)
        traffic.add(entry)
        try {
            action(entry)
        } catch (e: IOException) {
            entry.error = describe(e)
        } finally {
            entry.finish()
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun respondText(out: OutputStream, status: Int, text: String) {
        val body = text.toByteArray()
        HttpWire.writeHead(
            out, "HTTP/1.1 $status ${HttpStatus.resolve(status)?.reasonPhrase.orEmpty()}",
            listOf(Header("Content-Type", "text/plain; charset=utf-8"), Header("Content-Length", body.size.toString()), Header("Connection", "close")),
        )
        out.write(body)
        out.flush()
    }

    private fun merge(headers: List<Header>, overrides: Map<String, String>): List<Header> =
        headers.without(*overrides.keys.toTypedArray()) + overrides.map { Header(it.key, it.value) }.withoutHopByHop()

    private fun guessContentType(body: ByteArray): String {
        val text = String(body.copyOf(minOf(body.size, 512)), UTF_8).trimStart()
        return when {
            text.startsWith("{") || text.startsWith("[") -> "application/json; charset=utf-8"
            text.startsWith("<!doctype html", ignoreCase = true) || text.startsWith("<html", ignoreCase = true) -> "text/html; charset=utf-8"
            body.size > 3 && body[0] == 0x89.toByte() && body[1] == 'P'.code.toByte() -> "image/png"
            body.size > 3 && body[0] == 0xFF.toByte() && body[1] == 0xD8.toByte() -> "image/jpeg"
            else -> "text/plain; charset=utf-8"
        }
    }

    private fun describe(e: Exception): String = e.message?.let { "${e.javaClass.simpleName}: $it" } ?: e.javaClass.simpleName

    companion object {
        private const val EMULATOR_HOST_ALIAS = "10.0.2.2"
        private const val TLS_HANDSHAKE = 22
        private const val SERVER_SPEAKS_FIRST = -2
        private const val IDLE_TIMEOUT_MS = 5 * 60_000
        private const val FIRST_BYTE_TIMEOUT_MS = 3_000
        private const val CONNECT_TIMEOUT_MS = 15_000
        private val UPSTREAM_TIMEOUT: Duration = Duration.ofMinutes(2)
        private val REJECTED_TTL: Duration = Duration.ofMinutes(10)
        private val BODY_METHODS = setOf("POST", "PUT", "PATCH")
        private val HOP_BY_HOP = arrayOf(
            "Connection", "Keep-Alive", "Proxy-Connection", "Proxy-Authorization", "Proxy-Authenticate", "TE", "Trailer", "Transfer-Encoding", "Upgrade",
            "HTTP2-Settings",
        )

        private fun List<Header>.withoutConnection() = without("Connection", "Keep-Alive")

        private fun List<Header>.withoutHopByHop(): List<Header> {
            val listed = first("Connection")?.split(',')?.map { it.trim() }.orEmpty()
            return without(*HOP_BY_HOP, *listed.toTypedArray())
        }

        /** `host:port`, `[v6]:port` or `host`. */
        fun splitAuthority(authority: String, defaultPort: Int): Pair<String, Int> {
            val colon = authority.lastIndexOf(':')
            val hasPort = colon > authority.lastIndexOf(']') && colon > 0
            val host = (if (hasPort) authority.substring(0, colon) else authority).removeSurrounding("[", "]")
            val port = if (hasPort) authority.substring(colon + 1).toIntOrNull() ?: throw IOException("Bad port: $authority") else defaultPort
            if (host.isEmpty() || port !in 1..65535) throw IOException("Bad host: $authority")
            return host.lowercase() to port
        }

        private fun url(scheme: String, host: String, port: Int, target: String): String {
            val h = if (host.contains(':')) "[$host]" else host
            val defaultPort = if (scheme == "https") 443 else 80
            return "$scheme://$h${if (port == defaultPort) "" else ":$port"}$target"
        }

        /** Apps send characters java.net.URI does not accept, e.g. `|` or `{}` in the query. */
        fun sanitize(url: String): String {
            val out = StringBuilder(url.length)
            val hostEnd = url.indexOf('/', url.indexOf("://") + 3).let { if (it < 0) url.length else it }
            url.forEachIndexed { i, c ->
                val validPercent = c == '%' && i + 2 < url.length && url[i + 1].isHex() && url[i + 2].isHex()
                when {
                    i < hostEnd || validPercent || (c != '%' && c.code < 128 && (c.isLetterOrDigit() || c in URL_CHARS)) -> out.append(c)
                    // the request line was read as ISO-8859-1, so every char is one byte
                    else -> out.append("%%%02X".format(c.code and 0xff))
                }
            }
            return out.toString()
        }

        private fun Char.isHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
        private const val URL_CHARS = "-._~:/?@!$&'()*+,;="
    }
}
