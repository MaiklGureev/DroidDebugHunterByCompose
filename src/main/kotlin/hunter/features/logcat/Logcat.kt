package hunter.features.logcat

import hunter.core.ApplicationLog
import hunter.core.StreamingProcess
import hunter.core.StreamSession
import hunter.core.logHandledFailure
import hunter.core.tr
import hunter.features.android.Adb
import hunter.features.android.AndroidApp
import hunter.features.android.AndroidConnection
import hunter.features.android.logcatCapabilities
import hunter.features.settings.Settings
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

data class LogOptions(
    val buffer: String = "main + system + crash",
    val history: Int = 500,
    val appOnly: Boolean = false,
)

class LogcatSession(
    private val settings: Settings,
    private val serial: String,
    private val app: AndroidApp?,
    private val options: LogOptions,
    private val scope: CoroutineScope,
    private val onEntry: (LogEntry) -> Unit,
    private val log: (String) -> Unit,
    private val ended: () -> Unit,
) : StreamSession {
    private var process: StreamingProcess? = null
    private var reader: Job? = null
    private var watcher: Job? = null
    @Volatile private var stopping = false

    override suspend fun start() {
        val adb = Adb(settings)
        adb.requireOnline(serial)
        if (options.appOnly) {
            require(app?.uid != null) { tr("Select an app with a UID") }
            adb.validateApp(serial, app)
        }
        val capabilities = adb.logcatCapabilities(serial)
        val buffers =
            if (options.buffer == "main + system + crash") listOf("main", "system", "crash")
            else listOf(options.buffer)
        val uid = app?.uid?.takeIf { options.appOnly }
        val forcedUid = if (capabilities.filterUid && uid != null) uid.toString() else ""
        val target = "${AndroidConnection.forSerial(serial).title} $serial"
        val journal = currentCoroutineContext()[ApplicationLog]
        journal?.info("logcat", "Starting · $target · buffers=${buffers.joinToString()} · history=${options.history} · " +
            "UID=${uid ?: "all"} · supports -T=${capabilities.history}, --uid=${capabilities.filterUid}, -v uid=${capabilities.formatUid}")
        require(!options.appOnly || capabilities.filterUid || capabilities.formatUid) {
            tr("Firmware does not support exact UID filtering")
        }
        if (!capabilities.history) log(tr("Logcat on this device starts from the logs retained by Android. The initial line limit is unavailable."))
        val args = listOf(settings.adbCommand, "-s", serial) + capabilities.streamArgs(buffers, options.history, uid)
        val owned = StreamingProcess.start(args, terminateDescendants = false)
        process = owned
        val exit = CompletableDeferred<String>()
        val lastError = AtomicReference("")
        reader =
            scope.launch(Dispatchers.IO) {
                var buffer = options.buffer
                var previous: LogEntry? = null
                try {
                    val code =
                        owned.read(
                            { line ->
                                if (line.startsWith("---------")) {
                                    buffer = line.substringAfterLast(' ')
                                    previous = null
                                } else if (line.isNotEmpty()) {
                                    val entry =
                                        LogParser.parse(
                                            line,
                                            serial,
                                            buffer,
                                            forcedUid,
                                        )
                                            ?: previous?.copy(
                                                message = line,
                                                raw = line,
                                                id = java.util.UUID.randomUUID().toString(),
                                            )
                                            ?: if (!options.appOnly)
                                                LogEntry(
                                                    "",
                                                    "",
                                                    "",
                                                    "",
                                                    "V",
                                                    "",
                                                    line,
                                                    line,
                                                    serial,
                                                    buffer,
                                                )
                                            else null
                                    if (entry != null) {
                                        previous = entry
                                        if (!options.appOnly || entry.uid == app!!.uid.toString())
                                            onEntry(entry)
                                    }
                                }
                            },
                            { line ->
                                if (line.isNotBlank()) {
                                    lastError.set(line.take(1000))
                                    journal?.warning("logcat", "ADB stderr · $target · ${line.take(1000)}")
                                    log(line.take(1000))
                                }
                            },
                        )
                    if (!stopping) {
                        val detail = lastError.get()
                        val message = tr("Logcat exited: {0}", code) +
                            if (detail.isBlank()) "" else "\n$detail"
                        exit.complete(message)
                        journal?.warning("logcat", "ADB stream exited · $target · code=$code")
                        log(message)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logHandledFailure("logcat", "ADB stream reader failed", e)
                    exit.complete(e.message ?: e.javaClass.simpleName)
                    log("Logcat: ${e.message}")
                } finally {
                    if (!stopping) ended()
                }
            }
        if (options.appOnly)
            watcher =
                scope.launch {
                    try {
                        while (isActive) {
                            delay(5000)
                            adb.validateApp(serial, app!!)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logHandledFailure("logcat", "Android target validation failed", e)
                        log(tr("Logcat stopped: {0}", e.message))
                        ended()
                    }
                }
        val failure = withTimeoutOrNull(200) { exit.await() }
        check(failure == null) { failure.orEmpty() }
        journal?.info("logcat", "Reading · $target")
    }

    override suspend fun stop() =
        withContext<Unit>(NonCancellable) {
            stopping = true
            watcher?.cancelAndJoin()
            watcher = null
            process?.stop(false)
            reader?.cancelAndJoin()
            process = null
            reader = null
            currentCoroutineContext()[ApplicationLog]?.debug("logcat", "Stopped · $serial")
        }
}
