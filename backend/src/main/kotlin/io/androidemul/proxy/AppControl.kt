package io.androidemul.proxy

import io.androidemul.adb.AdbClient
import io.androidemul.adb.AdbException
import org.springframework.stereotype.Component

/** Restarting the app is the simplest way to make it request its data again. */
@Component
class AppControl(private val adb: AdbClient) {
    fun installedApps(serial: String, includeSystem: Boolean = false): List<String> =
        adb.shellOutput(serial, "pm list packages${if (includeSystem) "" else " -3"}").lines()
            .mapNotNull { it.trim().removePrefix("package:").ifEmpty { null } }.sorted()

    fun restart(serial: String, packageName: String) {
        require(PACKAGE.matches(packageName)) { "Invalid package name: $packageName" }
        val launcher = adb.shellOutput(
            serial, "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $packageName",
        ).lines().map { it.trim() }.firstOrNull { it.startsWith("$packageName/") }
            ?: throw AdbException("$packageName is not installed or has no launcher activity")
        val output = adb.shellOutput(serial, "am force-stop $packageName; am start -n '$launcher' 2>&1")
        if (output.contains("Error")) throw AdbException(output.trim())
    }

    private companion object {
        val PACKAGE = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
    }
}
