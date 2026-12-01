package hunter.features.traffic

import com.google.gson.JsonObject
import hunter.core.AppFiles
import hunter.core.ApplicationLog
import hunter.core.Processes
import hunter.core.StreamingProcess
import hunter.core.StreamSession
import hunter.core.flag
import hunter.core.json
import hunter.core.logHandledFailure
import hunter.core.parseObject
import hunter.core.text
import hunter.core.tr
import hunter.features.android.Adb
import hunter.features.android.AndroidApp
import hunter.features.android.AndroidConnection
import hunter.features.connection.FridaForward
import hunter.features.settings.Settings
import hunter.features.tools.ToolInspector
import hunter.features.tools.ToolPolicy
import hunter.ui.Check
import java.io.File
import java.net.ServerSocket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
import java.util.concurrent.Semaphore
import kotlinx.coroutines.*

enum class CaptureMode(private val titleKey: String, private val hintKey: String) {
    Proxy(
        "HTTP(S) proxy",
        "Rootless · device-wide system proxy over ADB reverse. For a single app, use WireGuard or Frida. HTTPS requires CA trust.",
    ),
    OkHttp(
        "Frida · OkHttp",
        "OkHttp 3/4 in the selected app. Requires root frida-server or a debuggable app + Gadget.",
    ),
    Native(
        "Frida · Native TLS",
        "Process TLS functions, HTTP/1 and HTTP/2. Static TLS functions and HTTP/3 may be unavailable.",
    ),
    Vpn(
        "VPN · WireGuard",
        "Rootless · WireGuard on Android. Package attribution uses the profile allowlist. HTTPS requires CA trust.",
    );

    val title
        get() = tr(titleKey)

    val isFrida
        get() = this == OkHttp || this == Native

    val capturesSingleApp
        get() = this != Proxy

    fun requiresRoot(gadget: Boolean) = isFrida && !gadget

    val hint
        get() = tr(hintKey)
}

internal const val WIREGUARD_TUNNEL = "ddh"
internal const val WIREGUARD_PROFILE = "$WIREGUARD_TUNNEL.conf"

class CaptureLock private constructor(private val channel: FileChannel, private val lock: FileLock) : AutoCloseable {
    override fun close() {
        try {
            channel.use { lock.release() }
        } finally {
            inProcess.release()
        }
    }

    companion object {
        // Avoid opening a second channel for the same lock in this JVM.
        private val inProcess = Semaphore(1)

        fun acquire(): CaptureLock = tryAcquire() ?: error(tr("Another session is using the capture store"))

        fun tryAcquire(): CaptureLock? {
            if (!inProcess.tryAcquire()) return null
            var acquired: CaptureLock? = null
            try {
                val channel = FileChannel.open(
                    File(AppFiles.capture, "compose-session.lock").toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
                try {
                    acquired = channel.tryLock()?.let { CaptureLock(channel, it) }
                    return acquired
                } finally {
                    if (acquired == null) channel.close()
                }
            } finally {
                if (acquired == null) inProcess.release()
            }
        }
    }
}

class ProxyLease(
    private val adb: Adb,
    private val serial: String,
    private val log: (String) -> Unit,
) {
    private val keys =
        listOf(
            "http_proxy",
            "global_http_proxy_host",
            "global_http_proxy_port",
            "global_http_proxy_exclusion_list",
            "global_proxy_pac_url",
        )
    private val original = linkedMapOf<String, String>()
    private val intended = linkedMapOf<String, String>()
    private var remote: String? = null
    private var host: String? = null
    private var touched = false

    suspend fun start(port: Int) {
        for (key in keys) original[key] = adb.shell(serial, "settings get global $key")
        val allocated =
            withContext(NonCancellable) {
                adb.device(serial, "reverse", "tcp:0", "tcp:$port", timeout = 5000)
                    .requireSuccess()
                    .toIntOrNull()
            }
        check(allocated != null && allocated in 1..65535) {
            tr("ADB reverse did not return a port")
        }
        remote = "tcp:$allocated"
        host = "tcp:$port"
        currentCoroutineContext().ensureActive()
        intended.putAll(
            mapOf(
                "http_proxy" to "127.0.0.1:$allocated",
                "global_http_proxy_host" to "127.0.0.1",
                "global_http_proxy_port" to "$allocated",
                "global_http_proxy_exclusion_list" to "",
                "global_proxy_pac_url" to "",
            )
        )
        touched = true
        for (key in keys.drop(1) + keys.first()) put(key, intended.getValue(key))
        currentCoroutineContext()[ApplicationLog]?.info(
            "capture", "Android proxy configured · $serial · ${remote} → ${host}",
        )
    }

    private suspend fun put(key: String, value: String) {
        adb.shell(serial, "settings put global $key ${Adb.quote(value)}")
    }

    suspend fun close() {
        if (touched) {
            var ours = true
            for (key in keys) {
                val current = adb.shell(serial, "settings get global $key")
                if (current != original[key] && current != intended[key]) ours = false
            }
            if (ours) {
                put("http_proxy", original["http_proxy"]?.takeUnless { it == "null" } ?: ":0")
                for (key in keys.drop(1) + keys.first()) {
                    if (original[key] == "null") adb.shell(serial, "settings delete global $key")
                    else put(key, original.getValue(key))
                }
                currentCoroutineContext()[ApplicationLog]?.info("capture", "Android proxy restored · $serial")
            } else log(tr("Proxy changed by another owner; new settings preserved"))
            touched = false
        }
        remote?.let { owned ->
            val mappings = adb.device(serial, "reverse", "--list", timeout = 5000).requireSuccess()
            if (
                mappings.lineSequence().any {
                    it.trim().split(Regex("\\s+")).takeLast(2) == listOf(owned, host)
                }
            )
                adb.device(serial, "reverse", "--remove", owned, timeout = 5000).requireSuccess()
        }
        remote = null
    }
}

class CaptureSession(
    private val settings: Settings,
    private val serial: String,
    private val mode: CaptureMode,
    private val app: AndroidApp?,
    private val scope: CoroutineScope,
    private val onEvent: suspend (JsonObject) -> Unit,
    private val log: (String) -> Unit,
    private val onEnded: (String) -> Unit,
) : StreamSession {
    private val adb = Adb(settings)
    private var process: StreamingProcess? = null
    private var reader: Job? = null
    private var proxy: ProxyLease? = null
    private var forward: FridaForward? = null
    private val gadgetRecovery = GadgetDebugRecovery()
    private var gadgetDebugState: GadgetDebugState? = null
    private var dataLock: CaptureLock? = null
    @Volatile private var stopping = false
    private val ready = CompletableDeferred<Unit>()

    override suspend fun start() {
        val journal = currentCoroutineContext()[ApplicationLog]
        val connectionId = "${AndroidConnection.forSerial(serial).title} $serial"
        val target = "$mode · $connectionId" + (app?.let { " · ${it.packageName} (user=${it.user}, uid=${it.uid})" } ?: "")
        val transport = when {
            mode.isFrida -> if (settings.gadget) "Gadget" else "frida-server"
            mode == CaptureMode.Vpn -> "WireGuard"
            else -> "ADB reverse"
        }
        journal?.info("capture", "Starting · $target · $transport" +
            if (mode.isFrida) " · spawn=${settings.spawn}" else "")
        val relevantTools =
            setOf("adb") + when (mode) {
                CaptureMode.Proxy -> setOf("goproxy")
                CaptureMode.Vpn -> setOf("python", "mitmproxy", "mitmproxyRs")
                else -> setOf("python", "frida", "fridaTools")
            }
        if (mode == CaptureMode.Proxy) {
            check(BundledProxy.version() == BundledProxy.VERSION)
        } else {
            val findings = ToolInspector.inspect(settings, relevantTools)
            findings.filter { it.id in relevantTools && it.warning }.forEach { log(it.summary) }
            // A manually installed module can import successfully without distribution metadata.
            // Unknown versions remain warnings; only failed checks block capture.
            val unavailable = findings.filter { it.id in relevantTools && it.failed }
            check(unavailable.isEmpty()) {
                tr("Prepare the required capture tools on Connection before starting: {0}",
                    unavailable.joinToString { it.title })
            }
        }
        adb.requireOnline(serial)
        if (mode.capturesSingleApp) {
            requireNotNull(app) { tr("Select an app") }
            adb.validateApp(serial, app)
        }
        withContext(Dispatchers.IO) { dataLock = CaptureLock.acquire() }
        if (mode.isFrida && settings.gadget) {
            check(restoreGadgetDebugState()) { tr("Could not restore the Android debug app") }
        }
        val args =
            if (mode == CaptureMode.Proxy) {
                prepareAssets(settings, locked = true)
                val port = withContext(Dispatchers.IO) { ServerSocket(0).use { it.localPort } }
                BundledProxy.command(port)
            } else if (mode == CaptureMode.Vpn) {
                prepareAssets(settings, if (mode == CaptureMode.Vpn) app else null, locked = true)
                val port =
                    if (mode == CaptureMode.Vpn)
                        settings.vpnPort.toIntOrNull()?.takeIf { it in 1024..65535 }
                            ?: error(tr("UDP port: 1024…65535"))
                    else withContext(Dispatchers.IO) { ServerSocket(0).use { it.localPort } }
                val command =
                    mutableListOf(
                        settings.pythonCommand,
                        "-u",
                        agent("proxy_backend.py"),
                        "--mode",
                        if (mode == CaptureMode.Vpn) "wireguard" else "regular",
                        "--confdir",
                        File(AppFiles.capture, "proxy").absolutePath,
                        "--port",
                        "$port",
                    )
                if (mode == CaptureMode.Vpn) {
                    val profile = profile(app!!, settings)
                    command +=
                        listOf(
                            "--endpoint",
                            endpoint(settings),
                            "--package",
                            app.packageName,
                            "--config-out",
                            File(profile, WIREGUARD_PROFILE).absolutePath,
                            "--keyfile",
                            File(profile, "keys.json").absolutePath,
                        )
                }
                command
            } else {
                val version = ToolInspector.fridaVersion(settings)
                journal?.info("capture", "Frida client=$version · target=${ToolPolicy.target("frida")} · $transport")
                if (version != ToolPolicy.target("frida")) log(ToolPolicy.notice("frida", version))
                var gadget: File? = null
                val connection: List<String>
                if (settings.gadget) {
                    require(settings.spawn) { tr("Enable app launch for Gadget") }
                    adb.requireGadgetAccess(serial, app!!)
                    val arch = adb.architecture(serial, app)
                    gadget =
                        File(settings.tools, "frida-gadget/frida-gadget-$version-android-$arch.so")
                    withContext(Dispatchers.IO) { Adb.validateElf(gadget, arch) }
                    connection = listOf("--device", serial, "--gadget", gadget.absolutePath)
                } else {
                    val opened = FridaForward.open(adb, serial)
                    forward = opened
                    currentCoroutineContext().ensureActive()
                    connection = listOf("--host", opened.address)
                }
                if (mode == CaptureMode.Native)
                    listOf(
                        settings.pythonCommand,
                        "-u",
                        agent("native_backend.py"),
                        "--package",
                        app!!.packageName,
                        "--uid",
                        app.uid?.toString() ?: "",
                    ) + connection + if (settings.spawn) listOf("--spawn") else emptyList()
                else
                    listOf(
                        settings.pythonCommand,
                        "-u",
                        "-m",
                        "frida_tools.repl",
                        if (settings.gadget) "-D" else "-H",
                        if (settings.gadget) serial
                        else checkNotNull(forward).address,
                        if (settings.spawn) "-f" else "-N",
                        app!!.packageName,
                        "-l",
                        agent("okhttp.js"),
                        "-q",
                        "-t",
                        "inf",
                        "--exit-on-error",
                        "--no-auto-reload",
                    ) +
                        (gadget?.let { listOf("--aux", "gadget=(string)${it.absolutePath}") }
                            ?: emptyList())
            }
        if (mode.isFrida && settings.gadget) {
            val state = GadgetDebugState.save(checkNotNull(app)) { adb.shell(serial, it) }
            gadgetDebugState = state
            gadgetRecovery.remember(serial, state)
        }
        val owned =
            StreamingProcess.start(
                args,
                settings.environment(
                    if (mode == CaptureMode.Proxy || mode == CaptureMode.Vpn) "proxy" else "capture"
                ),
            )
        process = owned
        val ended = CompletableDeferred<String>()
        val engineOutput = java.util.concurrent.atomic.AtomicReference("")
        fun rememberOutput(line: String) {
            if (line.isNotBlank() && !line.contains("PrivateKey", true))
                engineOutput.updateAndGet { (it + "\n" + line).takeLast(4000) }
        }
        reader =
            scope.launch(Dispatchers.IO) {
                fun recordEnd(message: String) {
                    if (ended.complete(message)) ready.completeExceptionally(IllegalStateException(message))
                }
                try {
                    val code =
                        owned.read(
                            { line ->
                                val marker = line.indexOf("DDH_HTTP_EVENT:")
                                if (marker >= 0) {
                                    val event =
                                        runCatching { parseObject(line.substring(marker + 15)) }
                                            .getOrElse { error ->
                                                currentCoroutineContext()[ApplicationLog]?.warning(
                                                    "capture", "Malformed engine event · ${error.javaClass.simpleName}",
                                                )
                                                JsonObject().apply {
                                                    addProperty("kind", "diagnostic")
                                                    addProperty(
                                                        "message",
                                                        tr(
                                                            "Invalid engine event: {0}",
                                                            error.message,
                                                        ),
                                                    )
                                                    addProperty("rawBody", line.take(65536))
                                                    addProperty("rawEncoding", "text")
                                                    addProperty("rawTruncated", line.length > 65536)
                                                }
                                            }
                                    when (event.text("kind")) {
                                        "ready" -> ready.complete(Unit)
                                        "unsupported" ->
                                            recordEnd(captureFailure(event.text("message")))
                                        "app-not-running" ->
                                            recordEnd(tr("Open the app on Android before attaching Frida."))
                                        "ended" -> {
                                            val reason = event.text("reason")
                                            journal?.warning("capture", "Frida detached · $target · $transport · " +
                                                "reason=$reason · PID=${event.text("pid")} · ${event.text("summary")}")
                                            recordEnd(captureDetachMessage(reason))
                                        }
                                    }
                                    event.addProperty("deviceSerial", serial)
                                    if (!event.has("source"))
                                        event.addProperty("source", mode.title)
                                    onEvent(event)
                                } else if (line.isNotBlank() && !line.contains("PrivateKey", true)) {
                                    rememberOutput(line)
                                    log(line.take(4000))
                                }
                            },
                            { if (!it.contains("PrivateKey", true)) { rememberOutput(it); log(it.take(4000)) } },
                        )
                    if (!stopping) {
                        if (!ended.isCompleted) {
                            val reason = tr("The engine exited (code {0}). See the journal.", code)
                            val detail = reason + engineOutput.get()
                            val message = if (mode.isFrida) captureFailure(detail) else detail
                            recordEnd(if (ready.isCompleted && message == detail) reason else message)
                        }
                        journal?.warning("capture", "Engine exited · $target · $transport · code=$code · ${ended.await()}")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logHandledFailure("capture", "Engine output reader failed", e)
                    recordEnd(tr("Engine error: {0}", e.message))
                } finally {
                    if (!stopping) onEnded(
                        if (ended.isCompleted) withContext(NonCancellable) { ended.await() }
                        else tr("The capture engine exited. See the journal for details."),
                    )
                }
            }
        withTimeout(45000) { ready.await() }
        if (ended.isCompleted) error(ended.await())
        gadgetDebugState?.let { state ->
            gadgetRecovery.remember(serial, state.copy(interrupted = false))
            if (state.canRestoreWhileAttached && restoreGadgetDebugState()) gadgetDebugState = null
        }
        if (mode == CaptureMode.Proxy) {
            proxy = ProxyLease(adb, serial, log)
            proxy!!.start(args.last().toInt())
        }
        journal?.info("capture", "Active · $target · $transport")
    }

    private suspend fun restoreGadgetDebugState(): Boolean = try {
        withTimeoutOrNull(10000) {
            gadgetRecovery.restore(serial) { adb.shell(serial, it) }
            true
        } ?: error(tr("Timed out restoring the Android debug app"))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val message = tr("Could not restore the Android debug app")
        logHandledFailure("capture", message, e)
        log("$message · ${e.message}")
        false
    }

    override suspend fun stop() =
        withContext(NonCancellable) {
            stopping = true
            suspend fun cleanup(name: String, block: suspend () -> Unit) {
                try {
                    withTimeout(15000) { block() }
                } catch (e: Exception) {
                    logHandledFailure("capture", "Cleanup failed · $name", e)
                    log("$name: ${e.message}")
                }
            }
            cleanup(tr("Restoring proxy")) { proxy?.close() }
            proxy = null
            cleanup(tr("Stopping engine")) {
                process?.stop(mode != CaptureMode.OkHttp)
                reader?.join()
            }
            process = null
            reader?.cancel()
            reader = null
            if (gadgetDebugState != null) {
                restoreGadgetDebugState()
                gadgetDebugState = null
            }
            if (mode == CaptureMode.Vpn)
                cleanup("WireGuard") {
                    adb.shell(
                        serial,
                        "am broadcast -a com.wireguard.android.action.SET_TUNNEL_DOWN --es tunnel $WIREGUARD_TUNNEL -p com.wireguard.android",
                    )
                    log(tr("Check that the WireGuard tunnel is disabled on Android"))
                }
            cleanup("ADB forward") { forward?.close() }
            forward = null
            dataLock?.close()
            dataLock = null
        }

    companion object {
        fun agent(name: String) = File(AppFiles.runtime, "agents/$name").absolutePath

        fun endpoint(settings: Settings): String {
            require(
                settings.vpnHost.matches(Regex("(?:[A-Za-z0-9][A-Za-z0-9.\\-]*|\\[[a-fA-F0-9:]+])"))
            ) {
                tr("Enter a computer IP / DNS name reachable from Android")
            }
            require(settings.vpnPort.toIntOrNull() in 1024..65535) { tr("UDP port: 1024…65535") }
            return "${settings.vpnHost}:${settings.vpnPort}"
        }

        fun profile(app: AndroidApp, settings: Settings): File {
            val hash =
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest("${app.packageName}|${app.user}|${endpoint(settings)}".toByteArray())
                    .take(12)
                    .joinToString("") { "%02x".format(it) }
            return File(AppFiles.capture, "vpn/$hash")
        }

        suspend fun prepareAssets(
            settings: Settings,
            app: AndroidApp? = null,
            locked: Boolean = false,
        ): String =
            withContext(Dispatchers.IO) {
                val lock = if (!locked) CaptureLock.acquire() else null
                try {
                    if (app == null) BundledProxy.prepare()
                    else BundledProxy.prepare(profile(app, settings), endpoint(settings), app.packageName)
                } finally {
                    lock?.close()
                }
            }
    }
}

/** Immutable copies make in-flight response updates visible in every open detail window. */
fun applyCaptureEvent(existing: Exchange?, event: JsonObject, name: String = ""): Exchange? {
    fun body() = Body(event.text("body"), event.text("encoding", "text"), event.flag("complete"))
    return when (event.text("kind")) {
        "request" ->
            existing?.takeUnless { it.raw }
                ?: Exchange(
                    id = event.text("id").ifBlank { java.util.UUID.randomUUID().toString() },
                    startedAt = event.text("startedAt", java.time.OffsetDateTime.now().toString()),
                    method = event.text("method"),
                    url = event.text("url"),
                    packageName = event.text("packageName"),
                    appName = name,
                    uid = event.text("uid"),
                    appId = event.text("appId"),
                    source = event.text("source"),
                    serial = event.text("deviceSerial"),
                    version = event.text("httpVersion", "HTTP/1.1"),
                    requestHeaders = event.headers(),
                    request = body(),
                    hasBody = event.flag("hasBody") || event.text("body").isNotEmpty(),
                    diagnostic = existing?.diagnostic ?: "",
                    diagnosticBody = existing?.diagnosticBody,
                )
        "request_update" ->
            existing?.copy(
                request = body(),
                hasBody = existing.hasBody || event.text("body").isNotEmpty(),
            )
        "response" ->
            existing?.copy(
                status = event.text("status").toIntOrNull(),
                statusText = event.text("statusText"),
                responseHeaders = event.headers(),
                response = body(),
                duration = event.text("durationMs").toDoubleOrNull(),
                version = event.text("httpVersion", existing.version),
            )
        "error" ->
            existing?.copy(
                error = event.text("message"),
                diagnostic = json.toJson(event),
                duration = event.text("durationMs").toDoubleOrNull(),
            )
        "diagnostic",
        "stream" ->
            (existing
                    ?: Exchange(
                        id = event.text("id").ifBlank { java.util.UUID.randomUUID().toString() },
                        method = "RAW",
                        url = event.text("url"),
                        source = event.text("source"),
                        serial = event.text("deviceSerial"),
                        raw = true,
                        packageName = event.text("packageName"),
                        appName = name,
                        uid = event.text("uid"),
                        appId = event.text("appId"),
                    ))
                .copy(
                    error = event.text("error"),
                    diagnostic = json.toJson(event),
                    diagnosticBody =
                        Body(
                            event.text("rawBody"),
                            event.text("rawEncoding", "base64"),
                            !event.flag("rawTruncated"),
                        ),
                )
        else -> null
    }
}

data class CaptureCheck(val title: String, val ready: Boolean?, val detail: String)
