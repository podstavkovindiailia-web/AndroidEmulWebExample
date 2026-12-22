package io.androidemul.proxy

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonMapperBuilder
import com.fasterxml.jackson.module.kotlin.readValue
import io.androidemul.adb.AdbClient
import io.androidemul.stream.DeviceSessionManager
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.http.HttpClient
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.concurrent.withLock

data class InterceptionStatus(
    val serial: String,
    val active: Boolean,
    val proxyPort: Int? = null,
    /** The CA is in the system store: HTTPS of every app without certificate pinning is readable. */
    val systemCertificate: Boolean? = null,
    val note: String? = null,
    /** Hosts passed through untouched because the app refused the certificate. */
    val rejectedHosts: List<String> = emptyList(),
)

/** Switches interception on and off per device and keeps the device configured (reboots, adb reconnects, crashes). */
@Service
class InterceptionService(
    private val adb: AdbClient,
    private val sessions: DeviceSessionManager,
    private val props: InterceptionProperties,
) : DisposableBean {
    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper: ObjectMapper = jacksonMapperBuilder().build()

    val ca by lazy { CertificateAuthority(props.dataDir) }
    val rules = RuleStore(props.dataDir.resolve("rules.json"), mapper)
    val traffic = TrafficLog(props.maxRequests)

    private val setup by lazy { DeviceProxySetup(adb, ca) }
    private val upstreamTls: SSLContext by lazy { if (props.upstreamInsecure) trustEverything() else SSLContext.getDefault() }
    private val client: HttpClient by lazy {
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(15)).sslContext(upstreamTls).build()
    }

    private class Active(val proxy: InterceptProxy, @Volatile var certificate: CertificateState)

    /** What to undo on a device; saved to disk so that a crash does not leave the device with a dead proxy. */
    data class Change(val port: Int, val previousProxy: String? = null)

    private val lock = ReentrantLock()
    private val active = ConcurrentHashMap<String, Active>()
    private val changesFile = props.dataDir.resolve("devices.json")
    private val changes: MutableMap<String, Change> = ConcurrentHashMap(
        runCatching { if (Files.exists(changesFile)) mapper.readValue<Map<String, Change>>(Files.readAllBytes(changesFile)) else emptyMap() }
            .onFailure { log.warn("Cannot read {}: {}", changesFile, it.message) }
            .getOrDefault(emptyMap()),
    )

    fun status(serial: String): InterceptionStatus {
        val a = active[serial] ?: return InterceptionStatus(serial, active = false)
        return InterceptionStatus(serial, true, a.proxy.port, a.certificate.system, a.certificate.note, a.proxy.rejectedHosts())
    }

    /** Idempotent: calling it again re-applies the device configuration and retries the hosts that refused the certificate. */
    fun start(serial: String): InterceptionStatus = lock.withLock {
        requireSerial(serial)
        val certificate = setup.installCertificate(serial) { sessions.restart(serial) }
        val existing = active[serial]
        val proxy = existing?.proxy ?: newProxy(serial).start()
        try {
            configure(serial, proxy.port)
        } catch (e: Exception) {
            if (existing == null) proxy.close()
            throw e
        }
        proxy.forgetRejectedHosts()
        active[serial] = Active(proxy, certificate)
        log.info("[{}] Interception is on, port {}, system certificate: {}", serial, proxy.port, certificate.system)
        status(serial)
    }

    fun stop(serial: String): InterceptionStatus = lock.withLock {
        requireSerial(serial)
        // The device first: it must not be left with a proxy that is gone. If it is offline, maintain() finishes the job.
        runCatching { restore(serial) }.onFailure { log.warn("[{}] Cannot restore the proxy setting now: {}", serial, it.message) }
        active.remove(serial)?.proxy?.close()
        status(serial)
    }

    private fun configure(serial: String, port: Int) {
        if (!setup.hasReverse(serial, port)) setup.addReverse(serial, port)
        val address = "127.0.0.1:$port"
        val current = setup.currentProxy(serial)
        if (serial !in changes) {
            changes[serial] = Change(port, current?.takeIf { it != address })
        } else if (changes.getValue(serial).port != port) {
            changes[serial] = changes.getValue(serial).copy(port = port)
        }
        saveChanges()
        if (current != address) setup.setProxy(serial, address)
    }

    private fun restore(serial: String) {
        val change = changes[serial] ?: return
        // somebody may have changed the setting in the meantime
        if (setup.currentProxy(serial) == "127.0.0.1:${change.port}") setup.setProxy(serial, change.previousProxy)
        runCatching { setup.removeReverse(serial, change.port) }
        changes.remove(serial)
        saveChanges()
    }

    private fun saveChanges() = writeAtomically(changesFile, mapper.writeValueAsBytes(changes))

    /** Re-applies the configuration after a reboot / reconnect and cleans up devices left from a crashed run. */
    @Scheduled(initialDelay = 2_000, fixedDelay = 5_000)
    fun maintain() {
        if (changes.isEmpty() || !lock.tryLock()) return
        try {
            val online = adb.devices().filter { it.state == "device" }.map { it.serial }.toSet()
            for (serial in changes.keys.filter { it in online }) {
                try {
                    val a = active[serial]
                    if (a == null) {
                        restore(serial)
                        log.info("[{}] Restored the proxy setting changed earlier", serial)
                    } else if (!setup.hasReverse(serial, a.proxy.port) && setup.isBooted(serial)) {
                        log.info("[{}] The device was reconnected, configuring it again", serial)
                        a.certificate = setup.installCertificate(serial) { sessions.restart(serial) }
                        configure(serial, a.proxy.port)
                    }
                } catch (e: Exception) {
                    log.warn("[{}] {}", serial, e.message)
                }
            }
        } catch (e: Exception) {
            log.debug("maintain: {}", e.message)
        } finally {
            lock.unlock()
        }
    }

    override fun destroy() {
        active.keys.toList().forEach(::stop)
    }

    private fun newProxy(serial: String): InterceptProxy {
        val address = InetAddress.getByName(props.bindAddress)
        val taken = active.values.map { it.proxy.port }
        val socket = (props.basePort until props.basePort + props.maxDevices).filter { it !in taken }.firstNotNullOfOrNull { port ->
            try {
                ServerSocket(port, 256, address)
            } catch (e: IOException) {
                log.debug("Port {} is busy: {}", port, e.message)
                null
            }
        } ?: throw IllegalStateException("No free port for the proxy in ${props.basePort}..${props.basePort + props.maxDevices - 1}; set PROXY_PORT")
        return InterceptProxy(serial, socket, ca, rules, traffic, client, upstreamTls, props.hostAddress, mapper)
    }

    private fun requireSerial(serial: String) = require(DeviceSessionManager.SERIAL_PATTERN.matches(serial)) { "Invalid device serial" }

    /** X509ExtendedTrustManager on purpose: with it the JDK does not check the host name either. */
    private fun trustEverything(): SSLContext {
        val trust = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) = Unit
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    }

    private companion object {
        init {
            // the proxy has to forward the Host header of the app; read once, when the HttpClient classes are loaded
            System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host")
        }
    }
}
