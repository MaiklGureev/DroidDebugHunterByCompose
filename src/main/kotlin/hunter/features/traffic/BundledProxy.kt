package hunter.features.traffic

import hunter.core.AppFiles
import hunter.core.HostPlatform
import hunter.core.Processes
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The explicit proxy is shipped with the application; it never downloads code at runtime. */
object BundledProxy {
    const val VERSION = "1.9.2"
    private val filename get() = HostPlatform.current.executable("ddh-proxy")
    private val resource get() = "/native-proxy/${HostPlatform.current.key}/$filename"
    private val extraction = Mutex()

    suspend fun executable(): File = withContext(Dispatchers.IO) {
        extraction.withLock {
            val bytes = BundledProxy::class.java.getResourceAsStream(resource)?.use { it.readBytes() }
                ?: error("Bundled GoProxy is missing for ${HostPlatform.current.key}; rebuild the native application")
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            // A running process may lock its EXE on Windows. New builds get a different path.
            val file = File(AppFiles.runtime, "proxy/${HostPlatform.current.key}/$digest/$filename")
            if (!file.isFile || !file.readBytes().contentEquals(bytes)) AppFiles.atomicWrite(file, bytes)
            check(file.setExecutable(true, true) || file.canExecute()) { "Cannot execute bundled GoProxy: $file" }
            file
        }
    }

    suspend fun version(): String {
        val output = Processes.run(listOf(executable().absolutePath, "--version"), timeoutMs = 10000).requireSuccess()
        check(output.trim() == "GoProxy $VERSION") { "Unexpected bundled proxy version: $output" }
        return VERSION
    }

    suspend fun prepare(profile: File? = null, endpoint: String = "", packageName: String = ""): String {
        val args = mutableListOf(executable().absolutePath, "--prepare", "--confdir", File(AppFiles.capture, "proxy").absolutePath)
        if (profile != null) args += listOf(
            "--keys", File(profile, "keys.json").absolutePath,
            "--config", File(profile, WIREGUARD_PROFILE).absolutePath,
            "--metadata", File(profile, "metadata.json").absolutePath,
            "--endpoint", endpoint, "--package", packageName,
        )
        return Processes.run(args, timeoutMs = 45000).requireSuccess()
    }

    suspend fun command(port: Int): List<String> = listOf(
        executable().absolutePath, "--confdir", File(AppFiles.capture, "proxy").absolutePath,
        "--port", port.toString(),
    )
}
