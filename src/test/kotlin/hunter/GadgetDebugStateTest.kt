package hunter

import hunter.features.android.AndroidApp
import hunter.features.traffic.GadgetDebugRecovery
import hunter.features.traffic.GadgetDebugState
import java.nio.file.Path
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class GadgetDebugStateTest {
    private val target = AndroidApp("com.example.app", uid = 10123, user = 0, system = false)

    @Test
    fun `successful Gadget launch clears its debug setting without stopping the app`() = runTest {
        val android = DebugSettings("null\n0")
        val saved = GadgetDebugState.save(target, android::shell)
        android.value = "com.example.app\n1"

        assertTrue(saved.canRestoreWhileAttached)
        saved.copy(interrupted = false).restore(android::shell)
        assertEquals(listOf("am clear-debug-app"), android.writes)
    }

    @Test
    fun `interrupted Gadget launch also closes the waiting process`() = runTest {
        val android = DebugSettings("null\nnull")
        val saved = GadgetDebugState.save(target, android::shell)
        android.value = "com.example.app\n1"

        saved.restore(android::shell)
        assertEquals(
            listOf("am force-stop --user 0 'com.example.app'", "am clear-debug-app"),
            android.writes,
        )
    }

    @Test
    fun `restores an existing different debug app after detaching`() = runTest {
        val android = DebugSettings("com.example.other\n1")
        val saved = GadgetDebugState.save(target, android::shell)
        android.value = "com.example.app\n1"

        assertFalse(saved.canRestoreWhileAttached)
        saved.copy(interrupted = false).restore(android::shell)
        assertEquals(listOf("am set-debug-app -w --persistent 'com.example.other'"), android.writes)
    }

    @Test
    fun `preserves a user setting already equal to Frida's and newer debug selections`() = runTest {
        val android = DebugSettings("com.example.app\n1")
        val saved = GadgetDebugState.save(target, android::shell)

        saved.restore(android::shell)
        android.value = "com.example.new\n1"
        saved.restore(android::shell)
        assertTrue(android.writes.isEmpty())
    }

    @Test
    fun `interrupted cleanup survives a disconnect and restores only its device`(@TempDir directory: Path) = runTest {
        val android = DebugSettings("null\n0")
        val store = GadgetDebugRecovery(directory.toFile())
        store.remember("USB-123", GadgetDebugState.save(target, android::shell))
        android.value = "com.example.app\n1"

        assertFailsWith<IllegalStateException> {
            store.restore("USB-123") { command ->
                if (command == "am clear-debug-app") error("ADB device not found")
                android.shell(command)
            }
        }
        assertTrue(store.hasPending())

        val restarted = GadgetDebugRecovery(directory.toFile())
        assertFalse(restarted.restore("different-device") { error("Unexpected command for another device") })
        assertTrue(restarted.restore("USB-123", android::shell))
        assertEquals("null\n0", android.value)
        assertEquals(
            listOf("am force-stop --user 0 'com.example.app'", "am force-stop --user 0 'com.example.app'", "am clear-debug-app"),
            android.writes,
        )
        assertFalse(restarted.hasPending())
    }

    @Test
    fun `a newer debug selection discards stale recovery without changing Android`(@TempDir directory: Path) = runTest {
        val android = DebugSettings("null\n0")
        val store = GadgetDebugRecovery(directory.toFile())
        store.remember("USB-123", GadgetDebugState.save(target, android::shell))
        android.value = "com.example.new\n1"

        assertFalse(store.restore("USB-123", android::shell))
        assertTrue(android.writes.isEmpty())
        assertFalse(store.hasPending())
    }

    private class DebugSettings(var value: String) {
        val writes = mutableListOf<String>()

        fun shell(command: String): String {
            if (command == "settings get global debug_app && settings get global wait_for_debugger") return value
            writes += command
            if (command == "am clear-debug-app") value = "null\n0"
            return ""
        }
    }
}
