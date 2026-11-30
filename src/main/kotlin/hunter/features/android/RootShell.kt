package hunter.features.android

import hunter.core.CommandResult
import hunter.core.tr

/** Probe with id before executing a command; never retry a server launch with another su syntax. */
internal enum class AndroidRootShell {
    Direct, SuCommand, SuUid;

    fun command(command: String): String = when (this) {
        Direct -> "sh -c ${Adb.quote(command)}"
        SuCommand -> "su -c ${Adb.quote(command)}"
        SuUid -> "su 0 sh -c ${Adb.quote(command)}"
    }
}

internal suspend fun resolveRootShell(run: suspend (String) -> CommandResult): AndroidRootShell {
    val current = run("id -u")
    if (current.code == 0 && current.output.trim() == "0") return AndroidRootShell.Direct
    val help = run("su --help")
    val shell = if (help.text.contains("su [WHO [COMMAND...]]")) AndroidRootShell.SuUid
        else AndroidRootShell.SuCommand
    val probe = run(shell.command("id -u"))
    check(probe.code == 0 && probe.output.trim() == "0") {
        tr("Use a root-enabled test device or choose Gadget for a debuggable app.") + "\n" + probe.text
    }
    return shell
}
