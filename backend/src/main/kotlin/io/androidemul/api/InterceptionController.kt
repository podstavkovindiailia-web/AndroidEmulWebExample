package io.androidemul.api

import io.androidemul.adb.AdbException
import io.androidemul.proxy.CapturedBody
import io.androidemul.proxy.HarExport
import io.androidemul.proxy.Header
import io.androidemul.proxy.InterceptionService
import io.androidemul.proxy.InterceptionStatus
import io.androidemul.proxy.MockRule
import io.androidemul.proxy.TrafficEntry
import io.androidemul.proxy.TrafficKind
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class RequestSummary(
    val id: Long,
    val serial: String,
    val time: Instant,
    val kind: TrafficKind,
    val method: String,
    val url: String,
    val status: Int?,
    val contentType: String?,
    val requestSize: Long?,
    val responseSize: Long?,
    val durationMs: Long?,
    val ruleId: String?,
    val ruleName: String?,
    val error: String?,
) {
    companion object {
        fun of(e: TrafficEntry) = RequestSummary(
            e.id, e.serial, e.time, e.kind, e.method, e.url, e.status,
            e.responseHeaders.firstOrNull { it.name.equals("Content-Type", ignoreCase = true) }?.value,
            e.requestBody?.size, e.responseBody?.size, e.durationMs, e.ruleId, e.ruleName, e.error,
        )
    }
}

data class BodyDto(val size: Long, val truncated: Boolean, /** null for binary data */ val text: String?) {
    companion object {
        fun of(body: CapturedBody?) = body?.let { BodyDto(it.size, it.truncated, it.text()) }
    }
}

data class RequestDetails(
    val summary: RequestSummary,
    val requestHeaders: List<Header>,
    val requestBody: BodyDto?,
    val responseHeaders: List<Header>,
    val responseBody: BodyDto?,
) {
    companion object {
        fun of(e: TrafficEntry) =
            RequestDetails(RequestSummary.of(e), e.requestHeaders, BodyDto.of(e.requestBody), e.responseHeaders, BodyDto.of(e.responseBody))
    }
}

data class RuleDto(val rule: MockRule, /** How many responses it has produced since the start. */ val hits: Int)

@RestController
@RequestMapping("/api/interception")
class InterceptionController(private val service: InterceptionService) {

    @GetMapping("/devices/{serial}")
    fun status(@PathVariable serial: String): InterceptionStatus = service.status(serial)

    @PostMapping("/devices/{serial}/start")
    fun start(@PathVariable serial: String): InterceptionStatus = service.start(serial)

    @PostMapping("/devices/{serial}/stop")
    fun stop(@PathVariable serial: String): InterceptionStatus = service.stop(serial)

    @GetMapping("/requests")
    fun requests(
        @RequestParam(required = false) serial: String?,
        @RequestParam(required = false) query: String?,
        /** Also looked up in headers and bodies. */
        @RequestParam(required = false) text: String?,
        @RequestParam(defaultValue = "200") limit: Int,
    ): List<RequestSummary> = service.traffic.find(serial, query, limit.coerceIn(1, 1000), text).map(RequestSummary::of)

    /** The log as an HTTP Archive: opens in Charles, Proxyman, browser DevTools. */
    @GetMapping("/requests.har")
    fun har(@RequestParam(required = false) serial: String?): ResponseEntity<Map<String, Any?>> = ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"traffic.har\"")
        .body(HarExport.export(service.traffic.find(serial, null, Int.MAX_VALUE).asReversed()))

    @GetMapping("/requests/{id}")
    fun request(@PathVariable id: Long): ResponseEntity<RequestDetails> =
        service.traffic.get(id)?.let { ResponseEntity.ok(RequestDetails.of(it)) } ?: ResponseEntity.notFound().build()

    @DeleteMapping("/requests")
    fun clear(@RequestParam(required = false) serial: String?) = service.traffic.clear(serial)

    @GetMapping("/rules")
    fun rules(): List<RuleDto> = service.rules.all().map { RuleDto(it, service.rules.hits(it.id)) }

    /** Creates a rule, or updates the one with the given id. */
    @PostMapping("/rules")
    fun save(@RequestBody rule: MockRule): MockRule = service.rules.save(rule)

    @DeleteMapping("/rules/{id}")
    fun delete(@PathVariable id: String): ResponseEntity<Void> =
        if (service.rules.delete(id)) ResponseEntity.noContent().build() else ResponseEntity.notFound().build()

    @GetMapping("/ca.crt")
    fun certificate(): ResponseEntity<String> = ResponseEntity.ok()
        .header(HttpHeaders.CONTENT_TYPE, "application/x-x509-ca-cert")
        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"android-emul-web-ca.crt\"")
        .body(service.ca.pem)

    @ExceptionHandler(AdbException::class, IllegalStateException::class)
    fun unavailable(e: Exception) = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(mapOf("error" to e.message))

    @ExceptionHandler(IllegalArgumentException::class)
    fun badRequest(e: IllegalArgumentException) = ResponseEntity.badRequest().body(mapOf("error" to e.message))
}
