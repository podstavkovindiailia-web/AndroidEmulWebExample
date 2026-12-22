package io.androidemul.proxy

import org.springframework.boot.context.properties.ConfigurationProperties
import java.nio.file.Path

@ConfigurationProperties(prefix = "interception")
data class InterceptionProperties(
    /** Keeps the generated CA, the rules and the list of devices whose proxy setting was changed. */
    val dataDir: Path,
    /** Address the proxies listen on. Loopback is enough unless the adb server runs on another machine / outside the container. */
    val bindAddress: String = "127.0.0.1",
    /** Devices get ports basePort, basePort + 1, ... */
    val basePort: Int = 8888,
    val maxDevices: Int = 10,
    /** Accept any certificate of the real API server (test stands with self-signed certificates). */
    val upstreamInsecure: Boolean = false,
    /** Where `10.0.2.2` (the emulator's name for the host machine) really is, as seen from this process. */
    val hostAddress: String = "127.0.0.1",
    /** How many requests are kept in the log. */
    val maxRequests: Int = 1000,
)
