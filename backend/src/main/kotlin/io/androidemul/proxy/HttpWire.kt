package io.androidemul.proxy

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

data class Header(val name: String, val value: String)

fun List<Header>.first(name: String): String? = firstOrNull { it.name.equals(name, ignoreCase = true) }?.value
fun List<Header>.without(vararg names: String): List<Header> = filter { h -> names.none { it.equals(h.name, ignoreCase = true) } }

class RequestHead(val method: String, val target: String, val version: String, val headers: List<Header>)

/** Just enough HTTP/1.x to talk to the app on the device; the server side is handled by the JDK HttpClient. */
object HttpWire {
    private const val MAX_HEAD = 256 * 1024
    const val MAX_BODY = 64 * 1024 * 1024

    /** @return null if the client closed an idle connection. */
    fun readRequestHead(input: InputStream): RequestHead? {
        var line = readLine(input) ?: return null
        while (line.isEmpty()) line = readLine(input) ?: return null // tolerate CRLF between requests
        val parts = line.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw IOException("Bad request line: ${line.take(200)}")
        return RequestHead(parts[0], parts[1], parts[2], readHeaders(input))
    }

    fun readHeaders(input: InputStream): List<Header> {
        val headers = ArrayList<Header>()
        var size = 0
        while (true) {
            val line = readLine(input) ?: throw EOFException("Connection closed inside headers")
            if (line.isEmpty()) return headers
            size += line.length
            if (size > MAX_HEAD) throw IOException("Headers are too large")
            val colon = line.indexOf(':')
            if (colon <= 0) throw IOException("Bad header: ${line.take(200)}")
            headers += Header(line.substring(0, colon).trim(), line.substring(colon + 1).trim())
        }
    }

    fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(80)
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (buffer.size() == 0) return null
                throw EOFException("Connection closed inside a line")
            }
            if (b == '\n'.code) return buffer.toString(ISO_8859_1).removeSuffix("\r")
            if (buffer.size() >= MAX_HEAD) throw IOException("Line is too long")
            buffer.write(b)
        }
    }

    fun readBody(input: InputStream, headers: List<Header>): ByteArray {
        if (headers.first("Transfer-Encoding")?.contains("chunked", ignoreCase = true) == true) return readChunked(input)
        val length = headers.first("Content-Length")?.let { it.toLongOrNull() ?: throw IOException("Bad Content-Length: $it") } ?: 0
        if (length !in 0..MAX_BODY) throw IOException("Request body is too large: $length bytes")
        return readExactly(input, length.toInt())
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val line = readLine(input) ?: throw EOFException("Connection closed inside a chunked body")
            val size = line.substringBefore(';').trim().toIntOrNull(16)?.takeIf { it >= 0 } ?: throw IOException("Bad chunk size: ${line.take(50)}")
            if (size == 0) {
                readHeaders(input) // trailers
                return out.toByteArray()
            }
            if (size > MAX_BODY - out.size()) throw IOException("Request body is too large")
            out.write(readExactly(input, size))
            readLine(input)
        }
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val bytes = input.readNBytes(length)
        if (bytes.size < length) throw EOFException("Connection closed inside a body")
        return bytes
    }

    fun writeHead(out: OutputStream, firstLine: String, headers: List<Header>) {
        val head = StringBuilder(firstLine).append("\r\n")
        for (h in headers) head.append(h.name).append(": ").append(h.value).append("\r\n")
        head.append("\r\n")
        out.write(head.toString().toByteArray(ISO_8859_1))
    }

    /** Undoes Content-Encoding. A body cut short (log limit) is decoded as far as possible. @return null for unknown encodings. */
    fun decode(body: ByteArray, encoding: String?): ByteArray? = when (encoding?.trim()?.lowercase()) {
        null, "", "identity" -> body
        "gzip", "x-gzip" -> inflate { GZIPInputStream(body.inputStream()) }
        "deflate" -> inflate { InflaterInputStream(body.inputStream()) }
        else -> null
    }

    private fun inflate(open: () -> InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        try {
            open().use { input ->
                val buffer = ByteArray(8192)
                while (out.size() < MAX_BODY) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
            }
        } catch (_: IOException) {
        }
        return out.toByteArray()
    }
}

/** Chunked transfer encoding; [finish] writes the last chunk but leaves the connection open. */
class ChunkedOutput(private val out: OutputStream) : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len == 0) return
        out.write("${len.toString(16)}\r\n".toByteArray())
        out.write(b, off, len)
        out.write("\r\n".toByteArray())
    }

    override fun flush() = out.flush()

    fun finish() = out.write("0\r\n\r\n".toByteArray())
}
