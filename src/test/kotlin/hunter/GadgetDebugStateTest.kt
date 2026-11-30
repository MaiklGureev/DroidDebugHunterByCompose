package hunter

import hunter.features.android.AndroidApp
import hunter.features.traffic.GadgetDebugState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GadgetDebugStateTest {
    private val target = AndroidApp("com.example.app", uid = 10123, user = 0, system = false)

    @Test
    fun `successful Gadget launch clears its debug setting without stopping the app`() = runTest {
        val android = DebugSettings("null\n0")
        val saved = GadgetDebugState.save(target, android::shell)
        android.value = "com.example.app\n1"

        assertTrue(saved.canRestoreWhileAttached)
        saved.restore()
        assertEquals(listOf("am clear-debug-app"), android.writes)
    }

    @Test
    fun `interrupted Gadget launch also closes the waiting process`() = runTest {
        val android = DebugSettings("null\nnull")
        val saved = GadgetDebugState.save(target, android::shell)
        android.value = "com.example.app\n1"

        saved.restore(stopInterruptedLaunch = true)
        assertEquals(
            listOf("am clear-debug-app", "am force-stop --user 0 'com.example.app'"),
            android.writes,
        )
    }

    @Test
    fun `restores an existing different debug app after detaching`() = runTest {
        val android = DebugSettings("com.example.other\n1")
        val saved = GadgetDebugState.save(target, android::shell)
        android.value = "com.example.app\n1"

        assertFalse(saved.canRestoreWhileAttached)
        saved.restore()
        assertEquals(listOf("am set-debug-app -w --persistent 'com.example.other'"), android.writes)
    }

    @Test
    fun `preserves a user setting already equal to Frida's and newer debug selections`() = runTest {
        val android = DebugSettings("com.example.app\n1")
        val saved = GadgetDebugState.save(target, android::shell)

        saved.restore(stopInterruptedLaunch = true)
        android.value = "com.example.new\n1"
        saved.restore(stopInterruptedLaunch = true)
        assertTrue(android.writes.isEmpty())
    }

    private class DebugSettings(var value: String) {
        val writes = mutableListOf<String>()

        fun shell(command: String): String {
            if (command == "settings get global debug_app && settings get global wait_for_debugger") return value
            writes += command
            return ""
        }
    }
}
