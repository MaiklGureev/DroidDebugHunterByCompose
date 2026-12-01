package hunter

import hunter.core.CommandResult
import hunter.features.android.AndroidRootShell
import hunter.features.android.resolveRootShell
import kotlin.test.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

class AndroidRootShellTest {
    @Test
    fun `root adbd does not invoke su`() = runTest {
        val commands = mutableListOf<String>()
        val shell = resolveRootShell {
            commands += it
            CommandResult(0, "0\n", "")
        }
        assertEquals(AndroidRootShell.Direct, shell)
        assertEquals(listOf("id -u"), commands)
    }

    @Test
    fun `AOSP su uses uid and shell arguments instead of dash c`() = runTest {
        val commands = mutableListOf<String>()
        val shell = resolveRootShell {
            commands += it
            when (it) {
                "id -u" -> CommandResult(0, "2000", "")
                "su --help" -> CommandResult(0, "", "usage: su [WHO [COMMAND...]]")
                "su 0 sh -c 'id -u'" -> CommandResult(0, "0", "")
                else -> error("Unexpected root probe: $it")
            }
        }
        assertEquals(AndroidRootShell.SuUid, shell)
        assertEquals(3, commands.size)
        assertEquals("su 0 sh -c 'echo '\\''quoted'\\'''", shell.command("echo 'quoted'"))
    }

    @Test
    fun `Magisk style su uses command option`() = runTest {
        val shell = resolveRootShell {
            when (it) {
                "id -u" -> CommandResult(0, "2000", "")
                "su --help" -> CommandResult(0, "Usage: su [options] [USER [COMMAND...]]\n-c, --command", "")
                "su -c 'id -u'" -> CommandResult(0, "0", "")
                else -> error("Unexpected root probe: $it")
            }
        }
        assertEquals(AndroidRootShell.SuCommand, shell)
    }

    @Test
    fun `AOSP su without recognizable help falls back only to a safe UID probe`() = runTest {
        val commands = mutableListOf<String>()
        val shell = resolveRootShell {
            commands += it
            when (it) {
                "id -u" -> CommandResult(0, "2000", "")
                "su --help" -> CommandResult(1, "", "")
                "su -c 'id -u'" -> CommandResult(1, "", "su: invalid uid/gid '-c'")
                "su 0 sh -c 'id -u'" -> CommandResult(0, "0", "")
                else -> error("Unexpected root probe: $it")
            }
        }
        assertEquals(AndroidRootShell.SuUid, shell)
        assertEquals(listOf("id -u", "su --help", "su -c 'id -u'", "su 0 sh -c 'id -u'"), commands)
    }

    @Test
    fun `installed su without root permission does not report root available`() = runTest {
        val failure = assertFailsWith<IllegalStateException> {
            resolveRootShell {
                when (it) {
                    "id -u" -> CommandResult(0, "2000", "")
                    "su --help" -> CommandResult(0, "usage: su [WHO [COMMAND...]]", "")
                    else -> CommandResult(1, "", "Permission denied")
                }
            }
        }
        assertContains(failure.message.orEmpty(), "Permission denied")
    }

    @Test
    fun `root probe propagates cancellation`() = runTest {
        assertFailsWith<CancellationException> {
            resolveRootShell { throw CancellationException("cancelled") }
        }
    }
}
