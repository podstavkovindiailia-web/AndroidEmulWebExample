package io.androidemul.proxy

import io.androidemul.adb.AdbClient
import io.androidemul.adb.AdbException
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.time.Duration

data class CertificateState(
    /** true = in the system store, trusted by every app without pinning. */
    val system: Boolean,
    /** What the user has to know or do; null if everything works. */
    val note: String? = null,
)

/**
 * Points a device at the proxy with nothing but adb:
 *  - `adb reverse` makes the proxy reachable as 127.0.0.1 on the device (works for emulators and real devices);
 *  - `settings put global http_proxy` switches the traffic to it;
 *  - the CA goes to the system store when root is available. The store is covered by a tmpfs, so /system stays untouched
 *    and a reboot removes the certificate.
 */
class DeviceProxySetup(private val adb: AdbClient, private val ca: CertificateAuthority) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun isBooted(serial: String): Boolean = adb.shellOutput(serial, "getprop sys.boot_completed").trim() == "1"

    // ------------------------------------------------------------------ proxy setting

    /** The proxy the device uses now; null if there is none. */
    fun currentProxy(serial: String): String? =
        adb.shellOutput(serial, "settings get global http_proxy").trim().takeIf { PROXY_VALUE.matches(it) }

    fun setProxy(serial: String, value: String?) {
        // ":0" switches the proxy off at once; deleting the setting would only work after a reboot
        val output = adb.shellOutput(serial, "settings put global http_proxy ${value ?: ":0"}").trim()
        if (output.isNotEmpty()) throw AdbException("Cannot change the proxy setting: $output")
    }

    fun hasReverse(serial: String, port: Int): Boolean = adb.command(serial, "reverse", "--list").contains("tcp:$port tcp:$port")

    fun addReverse(serial: String, port: Int) {
        adb.command(serial, "reverse", "tcp:$port", "tcp:$port")
    }

    fun removeReverse(serial: String, port: Int) {
        if (hasReverse(serial, port)) adb.command(serial, "reverse", "--remove", "tcp:$port")
    }

    // ------------------------------------------------------------------ certificate

    /**
     * @param onAdbdRestart called when `adb root` restarted adbd: all shells, the video and the port mappings are gone
     */
    fun installCertificate(serial: String, onAdbdRestart: () -> Unit): CertificateState {
        val file = "$DEVICE_TMP/${ca.androidFileName}"
        val script = "$DEVICE_TMP/android-emul-web-ca.sh"
        push(serial, ca.pem, file)
        push(serial, INSTALL_SCRIPT.replace("@CERT@", ca.androidFileName), script)
        try {
            val shell = rootShell(serial, onAdbdRestart) ?: return manual(serial, file, "root is not available on this device")
            val output = adb.shellOutput(serial, "$shell sh $script 2>&1; true", INSTALL_TIMEOUT).trim()
            log.debug("[{}] certificate: {}", serial, output)
            return if (output.lines().last() == "OK") CertificateState(system = true) else manual(serial, file, output.takeLast(500))
        } finally {
            runCatching { adb.shellOutput(serial, "rm -f $file $script") }
        }
    }

    /** @return the prefix for root commands ("" if adbd itself is root), or null */
    private fun rootShell(serial: String, onAdbdRestart: () -> Unit): String? {
        if (uid(serial) == "0") return ""
        if (runCatching { uid(serial, "su 0 ") }.getOrNull() == "0") return "su 0"
        val answer = runCatching { adb.command(serial, "root") }.getOrElse { it.message.orEmpty() }
        if (answer.contains("cannot run as root")) return null
        val deadline = System.nanoTime() + ROOT_TIMEOUT_NANOS
        while (System.nanoTime() < deadline) {
            Thread.sleep(500)
            // a network device has to be connected again after adbd restarts
            if (':' in serial) runCatching { adb.connect(serial) }
            if (runCatching { uid(serial) }.getOrNull() == "0") {
                onAdbdRestart()
                return ""
            }
        }
        onAdbdRestart()
        return null
    }

    private fun uid(serial: String, prefix: String = "") = adb.shellOutput(serial, "${prefix}id -u").trim()

    private fun manual(serial: String, file: String, reason: String): CertificateState {
        val copied = runCatching { adb.shellOutput(serial, "cp $file $DOWNLOAD_FILE") }.isSuccess
        log.warn("[{}] The CA is not in the system store: {}", serial, reason)
        return CertificateState(
            system = false,
            note = "HTTPS can be read only in apps that trust user certificates (debuggable builds with networkSecurityConfig). " +
                (if (copied) "Install $DOWNLOAD_FILE on the device: Settings > Security > Encryption & credentials > Install a certificate > CA certificate. " else "") +
                "Use an emulator image without Google Play (Google APIs / AOSP) to have it installed automatically. Reason: $reason",
        )
    }

    private fun push(serial: String, content: String, target: String) {
        val tmp = Files.createTempFile("android-emul-web", null)
        try {
            Files.writeString(tmp, content)
            adb.command(serial, "push", tmp.toString(), target)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private companion object {
        const val DEVICE_TMP = "/data/local/tmp"
        const val DOWNLOAD_FILE = "/sdcard/Download/android-emul-web-ca.crt"
        /** The script enters every running app; slow on emulators without hardware acceleration. */
        val INSTALL_TIMEOUT: Duration = Duration.ofMinutes(2)
        const val ROOT_TIMEOUT_NANOS = 20_000_000_000
        val PROXY_VALUE = Regex("[A-Za-z0-9._\\-\\[\\]:]+:[1-9]\\d*")

        /**
         * Covers /system/etc/security/cacerts with a tmpfs that also has our CA. The new store is complete before it is
         * mounted: an interrupted script never leaves the device without certificates. Since Android 14 the store lives in the
         * conscrypt APEX, mounted privately in every process: bind the same directory there for zygote (all future apps)
         * and for the apps that are already running.
         */
        val INSTALL_SCRIPT = """
            set -e
            STORE=/system/etc/security/cacerts
            APEX=/apex/com.android.conscrypt/cacerts
            CERT=@CERT@
            if [ ! -f ${'$'}STORE/${'$'}CERT ]; then
              NEW=/data/local/tmp/android-emul-web-cacerts
              mkdir -p ${'$'}NEW
              mount -t tmpfs tmpfs ${'$'}NEW
              if [ -d ${'$'}APEX ]; then cp ${'$'}APEX/* ${'$'}NEW/; else cp ${'$'}STORE/* ${'$'}NEW/; fi
              cp /data/local/tmp/${'$'}CERT ${'$'}NEW/
              chown root:root ${'$'}NEW ${'$'}NEW/*
              chmod 755 ${'$'}NEW
              chmod 644 ${'$'}NEW/*
              chcon u:object_r:system_file:s0 ${'$'}NEW ${'$'}NEW/*
              mount --bind ${'$'}NEW ${'$'}STORE
              umount ${'$'}NEW
              rmdir ${'$'}NEW
            fi
            if [ -d ${'$'}APEX ]; then
              for Z in ${'$'}(pidof zygote zygote64 || true); do
                # already done: apps started since then have inherited the mount
                if nsenter --mount=/proc/${'$'}Z/ns/mnt -- ls ${'$'}APEX/${'$'}CERT >/dev/null 2>&1; then continue; fi
                nsenter --mount=/proc/${'$'}Z/ns/mnt -- mount --bind ${'$'}STORE ${'$'}APEX
                for P in ${'$'}(ps -A -o PID,PPID | while read PID PARENT; do [ "${'$'}PARENT" = "${'$'}Z" ] && echo ${'$'}PID; done); do
                  nsenter --mount=/proc/${'$'}P/ns/mnt -- mount --bind ${'$'}STORE ${'$'}APEX 2>/dev/null || true
                done
              done
            fi
            echo OK
        """.trimIndent() + "\n"
    }
}
