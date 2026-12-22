package io.androidemul.proxy

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import java.util.regex.PatternSyntaxException

enum class RuleMode {
    /** Answer right away; the request never reaches the server. */
    MOCK,

    /** Send the request to the server and change its response. */
    MODIFY,
}

data class TextReplacement(val find: String, val replace: String = "", val regex: Boolean = false)

/** What to do with responses to matching requests. */
data class MockRule(
    val id: String = "",
    val name: String = "",
    val enabled: Boolean = true,
    /** Only for this device; null = all devices. */
    val serial: String? = null,
    /** HTTP method; null = any. */
    val method: String? = null,
    /** See [UrlPattern]. */
    val url: String = "",
    val mode: RuleMode = RuleMode.MOCK,
    /** null = 200 for MOCK, the server's status for MODIFY. */
    val status: Int? = null,
    /** Response headers to set (replace headers with the same name). */
    val headers: Map<String, String> = emptyMap(),
    /** Whole response body as text. In MODIFY mode null keeps the server's body. */
    val body: String? = null,
    /** Whole response body as Base64 (images etc.); wins over [body]. */
    val bodyBase64: String? = null,
    /** JSON path -> new value, applied to the body: `{"user.name": "Test", "items[*].price": 0}`. */
    @field:JsonInclude(JsonInclude.Include.NON_NULL, content = JsonInclude.Include.ALWAYS)
    val jsonSet: Map<String, JsonNode?> = emptyMap(),
    val replace: List<TextReplacement> = emptyList(),
    /** Artificial latency before the response. */
    val delayMs: Long = 0,
) {
    private val pattern by lazy { UrlPattern(url) }

    fun matches(serial: String, method: String, url: String): Boolean =
        enabled && (this.serial == null || this.serial == serial) &&
            (this.method == null || this.method.equals(method, ignoreCase = true)) && pattern.matches(url)

    /** @throws IllegalArgumentException with a message for the user */
    fun validate() {
        require(url.isNotBlank()) { "url is required" }
        UrlPattern(url)
        require(status == null || status in 200..599) { "status must be 200..599" }
        require(delayMs in 0..120_000) { "delayMs must be 0..120000" }
        jsonSet.keys.forEach { JsonPath.parse(it) }
        replace.forEach {
            require(it.find.isNotEmpty()) { "replace.find must not be empty" }
            if (it.regex) regex(it.find)
        }
        headers.forEach { (name, value) ->
            require(HEADER_NAME.matches(name) && value.none { it == '\r' || it == '\n' }) { "Invalid header: $name" }
        }
        bodyBase64?.let { decodeBase64(it) }
    }

    /** @param original decoded body of the server (empty in MOCK mode) */
    fun applyToBody(original: ByteArray, mapper: ObjectMapper): ByteArray {
        val base = bodyBase64?.let(::decodeBase64) ?: body?.toByteArray(UTF_8) ?: original
        if (jsonSet.isEmpty() && replace.isEmpty()) return base
        var text = String(base, UTF_8)
        for (r in replace) text = if (r.regex) text.replace(regex(r.find), r.replace) else text.replace(r.find, r.replace)
        if (jsonSet.isEmpty()) return text.toByteArray(UTF_8)
        var json = try {
            mapper.readTree(text)
        } catch (e: Exception) {
            throw IllegalStateException("jsonSet: the response body is not JSON", e)
        }
        for ((path, value) in jsonSet) json = JsonPath.parse(path).set(json, value ?: mapper.nullNode())
        return mapper.writeValueAsBytes(json)
    }

    private fun decodeBase64(value: String): ByteArray = try {
        Base64.getMimeDecoder().decode(value)
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("bodyBase64 is not valid Base64", e)
    }

    private companion object {
        val HEADER_NAME = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]+")
    }
}

private fun regex(pattern: String): Regex = try {
    Regex(pattern)
} catch (e: PatternSyntaxException) {
    throw IllegalArgumentException("Invalid regular expression: ${e.message}", e)
}

/**
 * URL filter of a rule, matched against the full URL with the query string:
 *  - `api.example.com/v1/user` - substring;
 *  - `https://api.example.com/v1/users/x*` - `*` is any text, the whole URL must match;
 *  - `regex:users/\d+$` - regular expression, found anywhere in the URL.
 */
class UrlPattern(pattern: String) {
    private val regex: Regex? = when {
        pattern.startsWith("regex:") -> regex(pattern.removePrefix("regex:"))
        '*' in pattern -> Regex(pattern.split('*').joinToString(".*") { Regex.escape(it) }.let { if ("://" in pattern) "^$it$" else "^(?:[a-z]+://)?$it$" })
        else -> null
    }
    private val substring = pattern

    fun matches(url: String): Boolean = regex?.containsMatchIn(url) ?: url.contains(substring, ignoreCase = true)
}

/** Small JSON path for assignments: `data.items[0].title`, `items[*].price`, `["key.with.dots"]`; `$` or `$.` prefix is optional. */
class JsonPath private constructor(private val steps: List<Step>) {
    private sealed interface Step
    private data class Key(val name: String) : Step
    private data class Index(val index: Int) : Step
    private data object Each : Step

    /** @return the new root (only differs from [root] for an empty path). Missing objects on the way are created. */
    fun set(root: JsonNode, value: JsonNode): JsonNode = set(root, 0, value)

    private fun set(node: JsonNode?, depth: Int, value: JsonNode): JsonNode {
        if (depth == steps.size) return value
        when (val step = steps[depth]) {
            is Key -> {
                val target = when {
                    node == null || node.isNull || node.isMissingNode -> JsonNodeFactory.instance.objectNode()
                    node.isObject -> node as ObjectNode
                    else -> throw IllegalStateException("jsonSet: '${step.name}' is looked up in ${node.nodeType}, not in an object")
                }
                target.set<JsonNode>(step.name, set(target.get(step.name), depth + 1, value))
                return target
            }
            is Index -> {
                val array = array(node)
                // index == size appends an element
                check(step.index <= array.size()) { "jsonSet: index ${step.index} is out of bounds, the array has ${array.size()} elements" }
                val updated = set(array.get(step.index), depth + 1, value)
                if (step.index == array.size()) array.add(updated) else array.set(step.index, updated)
                return array
            }
            Each -> {
                val array = array(node)
                for (i in 0 until array.size()) array.set(i, set(array.get(i), depth + 1, value))
                return array
            }
        }
    }

    private fun array(node: JsonNode?) = node as? ArrayNode
        ?: throw IllegalStateException("jsonSet: an index is applied to ${node?.nodeType ?: "a missing field"}, not to an array")

    companion object {
        private val STEP = Regex("""\.?([^.\[\]]+)|\[(\d{1,6})]|\[(\*)]|\["([^"]+)"]""")

        fun parse(path: String): JsonPath {
            val text = path.trim().removePrefix("$").removePrefix(".")
            val steps = ArrayList<Step>()
            var pos = 0
            while (pos < text.length) {
                val m = STEP.matchAt(text, pos) ?: throw IllegalArgumentException("Invalid JSON path '$path' at position $pos")
                val (key, index, each, quoted) = m.destructured
                steps += when {
                    key.isNotEmpty() -> Key(key)
                    index.isNotEmpty() -> Index(index.toInt())
                    each.isNotEmpty() -> Each
                    else -> Key(quoted)
                }
                pos = m.range.last + 1
            }
            return JsonPath(steps)
        }
    }
}
