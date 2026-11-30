package hunter.features.traffic

import hunter.core.tr
import hunter.features.android.Adb
import hunter.features.android.AndroidApp

/** Frida's rootless launch sets a persistent debug app before starting Android's activity. */
internal data class GadgetDebugState(
    val packageName: String,
    val user: Int,
    val originalPackage: String?,
    val originalWaiting: Boolean,
    val interrupted: Boolean = true,
) {
    // Restoring a selected debug app through Android can force-stop that package.
    val canRestoreWhileAttached: Boolean get() = originalPackage == null

    suspend fun restore(shell: suspend (String) -> String): Boolean {
        val current = read(shell)
        if (current == DebugApp(originalPackage, originalWaiting) || current != DebugApp(packageName, true))
            return false

        // Stop the paused process first so the owned setting stays recognizable if ADB drops here.
        if (interrupted && originalPackage != packageName)
            shell("am force-stop --user $user ${Adb.quote(packageName)}")
        if (originalPackage == null) {
            shell("am clear-debug-app")
        } else {
            val wait = if (originalWaiting) "-w " else ""
            shell("am set-debug-app ${wait}--persistent ${Adb.quote(originalPackage)}")
        }
        return true
    }

    private data class DebugApp(val packageName: String?, val waiting: Boolean)

    companion object {
        suspend fun save(app: AndroidApp, shell: suspend (String) -> String): GadgetDebugState {
            val original = read(shell)
            return GadgetDebugState(app.packageName, app.user, original.packageName, original.waiting)
        }

        private suspend fun read(shell: suspend (String) -> String): DebugApp {
            val values = shell("settings get global debug_app && settings get global wait_for_debugger")
                .lines().map(String::trim)
            check(values.size == 2 && values[1] in listOf("0", "1", "null")) {
                tr("Unexpected Android debugger settings")
            }
            val packageName = values.first().takeIf { it.isNotEmpty() && it != "null" }
            return DebugApp(packageName, packageName != null && values[1] == "1")
        }
    }
}
