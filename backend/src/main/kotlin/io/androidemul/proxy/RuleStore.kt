package io.androidemul.proxy

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Substitution rules, saved to [file]. The newest rule comes first and wins if several rules match a request. */
class RuleStore(private val file: Path, private val mapper: ObjectMapper) {
    @Volatile private var rules: List<MockRule> = load()
    private val hits = ConcurrentHashMap<String, AtomicInteger>()

    fun all(): List<MockRule> = rules

    fun get(id: String): MockRule? = rules.firstOrNull { it.id == id }

    fun find(serial: String, method: String, url: String): MockRule? = rules.firstOrNull { it.matches(serial, method, url) }

    fun hit(id: String) {
        hits.computeIfAbsent(id) { AtomicInteger() }.incrementAndGet()
    }

    fun hits(id: String): Int = hits[id]?.get() ?: 0

    /** Creates a rule, or replaces the one with the same id keeping its position. */
    @Synchronized
    fun save(rule: MockRule): MockRule {
        rule.validate()
        val saved = rule.copy(
            id = rule.id.ifBlank { UUID.randomUUID().toString().take(8) },
            name = rule.name.ifBlank { rule.url },
            method = rule.method?.trim()?.uppercase()?.ifEmpty { null },
            serial = rule.serial?.trim()?.ifEmpty { null },
        )
        store(if (rules.any { it.id == saved.id }) rules.map { if (it.id == saved.id) saved else it } else listOf(saved) + rules)
        return saved
    }

    @Synchronized
    fun delete(id: String): Boolean {
        if (get(id) == null) return false
        store(rules.filter { it.id != id })
        hits.remove(id)
        return true
    }

    private fun store(updated: List<MockRule>) {
        writeAtomically(file, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(updated))
        rules = updated
    }

    private fun load(): List<MockRule> = try {
        if (Files.exists(file)) mapper.readValue(Files.readAllBytes(file)) else emptyList()
    } catch (e: Exception) {
        LoggerFactory.getLogger(javaClass).error("Cannot read {}, starting without rules", file, e)
        // keep the unreadable file: the next save would overwrite it
        runCatching { Files.move(file, file.resolveSibling("${file.fileName}.broken"), StandardCopyOption.REPLACE_EXISTING) }
        emptyList()
    }
}

internal fun writeAtomically(file: Path, bytes: ByteArray) {
    Files.createDirectories(file.parent)
    val tmp = file.resolveSibling("${file.fileName}.tmp")
    Files.write(tmp, bytes)
    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
}
