package hunter.features.traffic

import hunter.core.AppFiles
import hunter.core.logHandledFailure
import hunter.core.tr
import hunter.features.android.Adb
import hunter.features.android.Device
import hunter.features.settings.Settings
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Record changes before Frida starts so cleanup can resume after transport loss or a desktop restart. */
internal class GadgetDebugRecovery(private val directory: File = File(AppFiles.capture, "gadget-debug")) {
    private fun record(serial: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(serial.toByteArray(Charsets.UTF_8))
        return File(directory, "${HexFormat.of().formatHex(digest)}.properties")
    }

    suspend fun hasPending(): Boolean = withContext(Dispatchers.IO) {
        directory.list()?.any { it.endsWith(".properties") } == true
    }

    // Capture and reconnect cleanup hold the same CaptureLock when using these records.
    suspend fun remember(serial: String, state: GadgetDebugState) = withContext(Dispatchers.IO) {
        val properties = Properties().apply {
            setProperty("package", state.packageName)
            setProperty("user", state.user.toString())
            setProperty("previousPackage", state.originalPackage.orEmpty())
            setProperty("previousWait", state.originalWaiting.toString())
            setProperty("interrupted", state.interrupted.toString())
        }
        val output = ByteArrayOutputStream()
        properties.store(output, null)
        AppFiles.atomicWrite(record(serial), output.toByteArray())
    }

    suspend fun restore(serial: String, shell: suspend (String) -> String): Boolean {
        val file = record(serial).toPath()
        val state = withContext(Dispatchers.IO) {
            if (Files.notExists(file)) return@withContext null
            val properties = Properties().apply { Files.newInputStream(file).use { load(it) } }
            GadgetDebugState(
                packageName = properties.getProperty("package"),
                user = properties.getProperty("user").toInt(),
                originalPackage = properties.getProperty("previousPackage").takeIf(String::isNotEmpty),
                originalWaiting = properties.getProperty("previousWait").toBooleanStrict(),
                interrupted = properties.getProperty("interrupted").toBooleanStrict(),
            )
        } ?: return false
        val restored = state.restore(shell)
        withContext(Dispatchers.IO) { Files.deleteIfExists(file) }
        return restored
    }

    suspend fun restoreConnected(settings: Settings, devices: List<Device>, report: (String) -> Unit) =
        withContext(Dispatchers.IO) {
            val pending = devices.filter { it.state == "device" && record(it.serial).isFile }
            if (pending.isEmpty()) return@withContext
            val lock = CaptureLock.tryAcquire() ?: return@withContext
            lock.use {
                val adb = Adb(settings)
                for (device in pending) {
                    try {
                        val restored = withTimeoutOrNull(10000) { restore(device.serial) { adb.shell(device.serial, it) } }
                            ?: error(tr("Timed out restoring the Android debug app"))
                        if (restored) report(tr("Restored Android debugger settings on {0}", device.label))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logHandledFailure("capture", tr("Could not restore the Android debug app"), e)
                    }
                }
            }
        }
}
