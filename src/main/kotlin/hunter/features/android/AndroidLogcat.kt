package hunter.features.android

import hunter.core.CommandResult

internal data class AndroidLogcat(
    val history: Boolean,
    val filterUid: Boolean,
    val formatUid: Boolean,
    val year: Boolean,
) {
    fun formatArgs() = buildList {
        addAll(listOf("-v", "threadtime"))
        if (year) addAll(listOf("-v", "year"))
        if (formatUid) addAll(listOf("-v", "uid"))
    }

    fun streamArgs(buffers: List<String>, count: Int, uid: Int?): List<String> = buildList {
        addAll(command)
        addAll(formatArgs())
        buffers.forEach { addAll(listOf("-b", it)) }
        if (history) addAll(listOf("-T", count.coerceIn(1, 5000).toString()))
        if (uid != null && filterUid) add("--uid=$uid")
        add(Adb.quote("*:V"))
    }

    companion object {
        val command = listOf("shell", "-T", "logcat")

        fun fromHelp(result: CommandResult): AndroidLogcat {
            val help = result.text
            fun flag(name: String) = Regex("(?m)^\\s*${Regex.escape(name)}(?=\\s|[<=,]|$)").containsMatchIn(help)
            fun format(name: String) = Regex("(?im)^\\s*$name\\b").containsMatchIn(help)
            return AndroidLogcat(flag("-T"), flag("--uid"), format("uid"), format("year"))
        }
    }
}

internal suspend fun Adb.logcatCapabilities(serial: String): AndroidLogcat {
    // Several Android versions write usage to stderr and return a nonzero status for --help.
    val result = device(serial, *AndroidLogcat.command.toTypedArray(), "--help", timeout = 5000)
    if (!result.text.contains("threadtime", ignoreCase = true)) result.requireSuccess()
    return AndroidLogcat.fromHelp(result)
}
