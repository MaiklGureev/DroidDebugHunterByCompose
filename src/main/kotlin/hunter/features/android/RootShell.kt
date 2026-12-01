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
    val shell = if (help.text.contains("su [WHO", ignoreCase = true) ||
        help.text.contains("invalid uid/gid", ignoreCase = true)) AndroidRootShell.SuUid
        else AndroidRootShell.SuCommand
    val probe = run(shell.command("id -u"))
    if (probe.code == 0 && probe.output.trim() == "0") return shell
    val verified = if (shell == AndroidRootShell.SuCommand &&
        probe.text.contains("invalid uid/gid", ignoreCase = true)) {
        val fallback = run(AndroidRootShell.SuUid.command("id -u"))
        if (fallback.code == 0 && fallback.output.trim() == "0") return AndroidRootShell.SuUid
        fallback
    } else probe
    error(
        tr("Use a root-enabled test device or choose Gadget for a debuggable app.") + "\n" + verified.text
    )
}
