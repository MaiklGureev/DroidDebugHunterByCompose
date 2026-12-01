package hunter

import hunter.core.CommandResult
import hunter.features.android.AndroidLogcat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidLogcatTest {
    @Test
    fun `reads help from stderr even when Android returns a nonzero exit code`() {
        val help = """
            -T <count>        Start from the most recent count lines.
            --uid=<uids>      Filter logs by UID.
            -v <format>       threadtime
              uid             Show UID.
              year            Show year.
        """.trimIndent()
        val capabilities = AndroidLogcat.fromHelp(CommandResult(1, "", help))
        assertEquals(
            listOf("shell", "-T", "logcat", "-v", "threadtime", "-v", "year", "-v", "uid",
                "-b", "main", "-b", "crash", "-T", "200", "--uid=10123", "'*:V'"),
            capabilities.streamArgs(listOf("main", "crash"), 200, 10123),
        )
    }

    @Test
    fun `starts a live stream on firmware without history or native UID filters`() {
        val capabilities = AndroidLogcat.fromHelp(CommandResult(0, """
            -v <format>       threadtime
              uid             Show UID.
        """.trimIndent(), ""))
        assertFalse(capabilities.history)
        assertFalse(capabilities.filterUid)
        assertTrue(capabilities.formatUid)
        assertEquals(
            listOf("shell", "-T", "logcat", "-v", "threadtime", "-v", "uid", "-b", "main", "'*:V'"),
            capabilities.streamArgs(listOf("main"), 500, 10123),
        )
    }
}
