package io.androidemul.proxy

import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64

/** HTTP Archive 1.2. Tunnels are left out: they have no request to show. */
object HarExport {
    fun export(entries: List<TrafficEntry>): Map<String, Any?> = mapOf(
        "log" to mapOf(
            "version" to "1.2",
            "creator" to mapOf("name" to "android-emul-web", "version" to "0.1.0"),
            "entries" to entries.filter { it.kind != TrafficKind.TUNNEL }.map(::entry),
        ),
    )

    private fun entry(e: TrafficEntry): Map<String, Any?> {
        val duration = e.durationMs ?: 0
        return mapOf(
            "startedDateTime" to e.time.toString(),
            "time" to duration,
            "request" to mapOf(
                "method" to e.method,
                "url" to e.url,
                "httpVersion" to "HTTP/1.1",
                "cookies" to emptyList<Any>(),
                "headers" to e.requestHeaders,
                "queryString" to queryParameters(e.url),
                "headersSize" to -1,
                "bodySize" to (e.requestBody?.size ?: 0),
            ) + listOfNotNull(
                e.requestBody?.let { "postData" to mapOf("mimeType" to e.requestHeaders.first("Content-Type").orEmpty(), "text" to it.text().orEmpty()) },
            ),
            "response" to mapOf(
                "status" to (e.status ?: 0),
                "statusText" to "",
                "httpVersion" to "HTTP/1.1",
                "cookies" to emptyList<Any>(),
                "headers" to e.responseHeaders,
                "content" to content(e),
                "redirectURL" to e.responseHeaders.first("Location").orEmpty(),
                "headersSize" to -1,
                "bodySize" to (e.responseBody?.size ?: 0),
            ),
            "cache" to emptyMap<String, Any>(),
            "timings" to mapOf("send" to 0, "wait" to duration, "receive" to 0),
        ) + listOfNotNull(e.error?.let { "comment" to it })
    }

    private fun content(e: TrafficEntry): Map<String, Any?> {
        val mimeType = e.responseHeaders.first("Content-Type").orEmpty()
        val body = e.responseBody ?: return mapOf("size" to 0, "mimeType" to mimeType)
        val text = body.text()
        return mapOf("size" to body.size, "mimeType" to mimeType) +
            if (text != null) mapOf("text" to text) else mapOf("text" to Base64.getEncoder().encodeToString(body.bytes), "encoding" to "base64")
    }

    private fun queryParameters(url: String): List<Header> = url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.map {
        Header(decode(it.substringBefore('=')), decode(it.substringAfter('=', "")))
    }

    private fun decode(value: String) = runCatching { URLDecoder.decode(value, UTF_8) }.getOrDefault(value)
}
