package io.androidemul.proxy

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MockRuleTest {
    private val mapper = jacksonObjectMapper()

    @Test
    fun `url patterns`() {
        val url = "https://api.example.com/v1/users/42?full=1"
        for (p in listOf("api.example.com/v1/users", "API.example.com", "https://api.example.com/v1/*", "*/users/*", "api.example.com/v1/users/42*", "regex:users/\\d+")) {
            assertTrue(UrlPattern(p).matches(url), p)
        }
        for (p in listOf("example.org", "https://api.example.com/v2/*", "*/users", "regex:users/\\d+$", "example.com/v1/users/42*")) {
            assertFalse(UrlPattern(p).matches(url), p)
        }
        assertTrue(UrlPattern("https://x.io/a?b=(1*").matches("https://x.io/a?b=(1)")) // everything but * is literal
    }

    private fun set(json: String, vararg values: Pair<String, String>): JsonNode {
        val rule = MockRule(url = "x", mode = RuleMode.MODIFY, jsonSet = values.associate { it.first to mapper.readTree(it.second) })
        rule.validate()
        return mapper.readTree(rule.applyToBody(json.toByteArray(), mapper))
    }

    @Test
    fun `json paths`() {
        val source = """{"user":{"name":"Иван"},"items":[{"price":1},{"price":2}],"a.b":1}"""
        assertEquals(mapper.readTree("""{"user":{"name":"Test"},"items":[{"price":0},{"price":0}],"a.b":2}"""),
            set(source, "user.name" to "\"Test\"", "$.items[*].price" to "0", "[\"a.b\"]" to "2"))
        assertEquals(mapper.readTree("""[{"x":{"y":null}},7]"""), set("[{}]", "[0].x.y" to "null", "[1]" to "7"))
        assertFailsWith<IllegalStateException> { set(source, "items[5].price" to "1") }
        assertFailsWith<IllegalStateException> { set("<html>", "a" to "1") }
        assertFailsWith<IllegalArgumentException> { set(source, "items[" to "1") }
    }

    @Test
    fun `text replacements`() {
        val rule = MockRule(url = "x", replace = listOf(TextReplacement("a.c", "[$1]"), TextReplacement("(\\d+)", "<$1>", regex = true)))
        assertEquals("[$<1>] abc <22>", String(rule.applyToBody("a.c abc 22".toByteArray(), mapper)))
    }

    @Test
    fun `invalid rules are rejected`() {
        for (rule in listOf(MockRule(), MockRule(url = "regex:("), MockRule(url = "x", status = 99), MockRule(url = "x", headers = mapOf("A" to "1\r\nB: 2")), MockRule(url = "x", bodyBase64 = "a"))) {
            assertFailsWith<IllegalArgumentException>(rule.toString()) { rule.validate() }
        }
    }

    @Test
    fun `store keeps rules on disk, newest first`(@TempDir dir: Path) {
        val file = dir.resolve("rules.json")
        val store = RuleStore(file, mapper)
        val old = store.save(MockRule(url = "example.com", jsonSet = mapOf("a" to null), method = "get"))
        val new = store.save(MockRule(url = "example.com/v1", serial = "emulator-5554"))
        assertEquals(new.id, store.find("emulator-5554", "GET", "https://example.com/v1")?.id)
        assertEquals(old.id, store.find("other", "GET", "https://example.com/v1")?.id)
        assertNull(store.find("other", "POST", "https://example.com/v1"))
        store.save(new.copy(enabled = false))

        val reloaded = RuleStore(file, mapper)
        assertEquals(listOf(new.id, old.id), reloaded.all().map { it.id })
        assertEquals(old.id, reloaded.find("emulator-5554", "GET", "https://example.com/v1")?.id)
        assertEquals(setOf("a"), reloaded.get(old.id)!!.jsonSet.keys)

        Files.writeString(file, "{broken")
        assertEquals(emptyList(), RuleStore(file, mapper).all())
        assertTrue(Files.exists(dir.resolve("rules.json.broken")))
    }
}
