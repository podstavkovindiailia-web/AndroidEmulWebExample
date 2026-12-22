package io.androidemul.proxy

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

enum class TrafficKind { HTTP, WEBSOCKET, TUNNEL }

/** Body as it was transferred, cut to [TrafficLog.MAX_BODY]. */
class CapturedBody(val bytes: ByteArray, val size: Long, private val headers: List<Header>) {
    val truncated: Boolean get() = bytes.size < size

    /** Decoded text or null for binary data. */
    fun text(): String? {
        val decoded = HttpWire.decode(bytes, headers.first("Content-Encoding")) ?: return null
        if (decoded.contains(0)) return null
        val decoder = UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        // a truncated body may end in the middle of a character
        for (cut in 0..(if (truncated) 3 else 0)) {
            try {
                return decoder.reset().decode(ByteBuffer.wrap(decoded, 0, maxOf(0, decoded.size - cut))).toString()
            } catch (_: CharacterCodingException) {
            }
        }
        return null
    }

    companion object {
        fun of(bytes: ByteArray, headers: List<Header>) =
            CapturedBody(if (bytes.size > TrafficLog.MAX_BODY) bytes.copyOf(TrafficLog.MAX_BODY) else bytes, bytes.size.toLong(), headers)
    }
}

/** One request; the response part is filled in when it is complete. */
class TrafficEntry(
    val id: Long,
    val serial: String,
    val kind: TrafficKind,
    val method: String,
    val url: String,
    val requestHeaders: List<Header> = emptyList(),
    val requestBody: CapturedBody? = null,
) {
    val time: Instant = Instant.now()
    private val startedAt = System.nanoTime()

    @Volatile var status: Int? = null
    @Volatile var responseHeaders: List<Header> = emptyList()
    @Volatile var responseBody: CapturedBody? = null
    @Volatile var durationMs: Long? = null
    @Volatile var error: String? = null
    /** The rule that produced / changed the response. */
    @Volatile var ruleId: String? = null
    @Volatile var ruleName: String? = null

    fun finish() {
        durationMs = (System.nanoTime() - startedAt) / 1_000_000
    }

    val weight: Long get() = (requestBody?.bytes?.size ?: 0).toLong() + (responseBody?.bytes?.size ?: 0)
}

/** The latest requests of all devices, bounded by count and by memory. */
class TrafficLog(private val maxEntries: Int) {
    private val ids = AtomicLong()
    private val entries = ArrayDeque<TrafficEntry>()

    fun nextId(): Long = ids.incrementAndGet()

    @Synchronized
    fun add(entry: TrafficEntry) {
        entries.addLast(entry)
        while (entries.size > maxEntries) entries.removeFirst()
    }

    /** Called when an entry got its body. */
    @Synchronized
    fun trim() {
        var total = entries.sumOf { it.weight }
        while (total > MAX_TOTAL && entries.size > 1) total -= entries.removeFirst().weight
    }

    @Synchronized
    fun get(id: Long): TrafficEntry? = entries.firstOrNull { it.id == id }

    /** Newest first. [query] is looked up in "METHOD url". */
    @Synchronized
    fun find(serial: String?, query: String?, limit: Int): List<TrafficEntry> =
        entries.asReversed().asSequence()
            .filter { serial == null || it.serial == serial }
            .filter { query.isNullOrBlank() || "${it.method} ${it.url}".contains(query.trim(), ignoreCase = true) }
            .take(limit)
            .toList()

    @Synchronized
    fun clear(serial: String?) {
        entries.removeAll { serial == null || it.serial == serial }
    }

    companion object {
        const val MAX_BODY = 512 * 1024
        private const val MAX_TOTAL = 128L * 1024 * 1024
    }
}
