package io.androidemul.proxy

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrafficLogTest {
    private val log = TrafficLog(3)

    private fun add(method: String, url: String, kind: TrafficKind = TrafficKind.HTTP, body: String? = null, response: String = "{}", gzip: Boolean = false): TrafficEntry {
        val headers = if (gzip) listOf(Header("Content-Encoding", "gzip")) else emptyList()
        val bytes = if (gzip) ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(response.toByteArray()) } }.toByteArray() else response.toByteArray()
        return TrafficEntry(log.nextId(), "a", kind, method, url, listOf(Header("Authorization", "Bearer t0ken")), body?.let { CapturedBody.of(it.toByteArray(), emptyList()) }).also {
            it.status = 200
            it.responseHeaders = headers
            it.responseBody = CapturedBody.of(bytes, headers)
            it.finish()
            log.add(it)
        }
    }

    @Test
    fun `searches urls, headers and decoded bodies`() {
        val login = add("POST", "https://api.io/login", body = """{"user":"Иван"}""")
        val profile = add("GET", "https://api.io/me", response = """{"name":"Пётр"}""", gzip = true)
        fun ids(text: String) = log.find(null, null, 10, text).map { it.id }
        assertEquals(listOf(login.id), ids("иван"))
        assertEquals(listOf(profile.id), ids("Пётр"))
        assertEquals(listOf(profile.id, login.id), ids("bearer T0KEN"))
        assertEquals(emptyList(), ids("nothing"))
        assertEquals(listOf(login.id), log.find("a", "POST https", 10).map { it.id })
        assertEquals(emptyList(), log.find("b", null, 10).map { it.id })
    }

    @Test
    fun `groups requests by endpoint and forgets the oldest`() {
        add("GET", "https://api.io/old")
        add("GET", "https://api.io/items?page=1")
        val last = add("GET", "https://api.io/items?page=2")
        add("POST", "https://api.io:8443/items")
        val endpoints = log.endpoints("a")
        assertEquals(listOf("GET api.io/items 2", "POST api.io:8443/items 1"), endpoints.map { "${it.method} ${it.host}${it.path} ${it.count}" })
        assertEquals(last.id, endpoints.first().lastId)
    }

    @Test
    fun `exports har`() {
        add("POST", "https://api.io/a?q=%D0%B0+b&x", body = "in", response = "out", gzip = true)
        add("CONNECT", "https://pinned.io/", TrafficKind.TUNNEL)
        val entry = jacksonObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(HarExport.export(log.find(null, null, 10)))["log"]["entries"].single()
        assertEquals("а b", entry["request"]["queryString"][0]["value"].textValue())
        assertEquals("in", entry["request"]["postData"]["text"].textValue())
        assertEquals("out", entry["response"]["content"]["text"].textValue())
        assertNull(entry["comment"])
    }
}
