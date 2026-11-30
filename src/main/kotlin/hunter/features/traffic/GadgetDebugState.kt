package hunter.features.traffic

import hunter.features.android.Adb
import hunter.features.android.AndroidApp

/** Frida's rootless launch sets a persistent debug app before starting Android's activity. */
internal class GadgetDebugState private constructor(
    private val app: AndroidApp,
    private val original: DebugApp,
    private val shell: suspend (String) -> String,
) {
    // Restoring a selected debug app through Android can force-stop that package.
    val canRestoreWhileAttached: Boolean get() = original.packageName == null

    suspend fun restore(stopInterruptedLaunch: Boolean = false) {
        val current = read(shell)
        if (current == original || current != DebugApp(app.packageName, waiting = true)) return

        val previous = original.packageName
        if (previous == null) {
            shell("am clear-debug-app")
        } else {
            val wait = if (original.waiting) "-w " else ""
            shell("am set-debug-app ${wait}--persistent ${Adb.quote(previous)}")
        }
        // Clearing the setting only affects future launches. An interrupted launch can still be paused.
        if (stopInterruptedLaunch && previous != app.packageName) {
            shell("am force-stop --user ${app.user} ${Adb.quote(app.packageName)}")
        }
    }

    private data class DebugApp(val packageName: String?, val waiting: Boolean)

    companion object {
        suspend fun save(app: AndroidApp, shell: suspend (String) -> String) =
            GadgetDebugState(app, read(shell), shell)

        private suspend fun read(shell: suspend (String) -> String): DebugApp {
            val values = shell("settings get global debug_app && settings get global wait_for_debugger")
                .lines().map(String::trim)
            val packageName = values.first().takeIf { it.isNotEmpty() && it != "null" }
            return DebugApp(packageName, packageName != null && values.getOrNull(1) == "1")
        }
    }
}
