package hunter

import com.sun.net.httpserver.HttpServer
import hunter.core.StreamingProcess
import hunter.core.parseObject
import hunter.core.text
import hunter.features.settings.Settings
import hunter.features.tools.ToolProvisioner
import hunter.features.tools.ToolStepState
import hunter.features.tools.toolComponents
import hunter.features.traffic.BundledProxy
import hunter.features.traffic.CaptureMode
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.io.TempDir

class BundledProxyTest {
    @Test
    fun `VPN preparation uses bundled native code without Python or mitmproxy`(@TempDir dir: Path) = runBlocking {
        val args = listOf(BundledProxy.executable().absolutePath, "--prepare", "--confdir", dir.resolve("proxy").toString(),
            "--keys", dir.resolve("keys.json").toString(), "--config", dir.resolve("profile.conf").toString(),
            "--metadata", dir.resolve("metadata.json").toString(), "--endpoint", "127.0.0.1:51820", "--package", "com.example.test")
        val first = hunter.core.Processes.run(args, mapOf("PYTHONHOME" to "nonexistent-python", "GOROOT" to "nonexistent-go")).requireSuccess()
        val keys = dir.resolve("keys.json").toFile().readText()
        assertTrue(parseObject(first).text("profileFingerprint").isNotBlank())
        assertTrue(dir.resolve("profile.conf").toFile().readText().contains("IncludedApplications = com.example.test"))
        hunter.core.Processes.run(args).requireSuccess()
        assertEquals(keys, dir.resolve("keys.json").toFile().readText())
        assertFalse(first.contains("server_key") || first.contains("client_key"))
    }

    @Test
    fun `ordinary proxy preparation is offline and independent of Python`(@TempDir dir: Path) = runBlocking {
        assertEquals(listOf("proxy"), CaptureMode.Proxy.toolComponents(false))
        assertEquals(listOf("python", "vpn-proxy", "wireguard"), CaptureMode.Vpn.toolComponents(false))
        val logs = mutableListOf<String>()
        val config = Settings(tools = dir.toString(), python = "nonexistent-python-for-proxy-check")
        val prepared = ToolProvisioner.prepare(config.copy(setup = config.setup.copy(offline = true)), listOf("proxy"), {}, logs::add)
        assertEquals(listOf("proxy"), prepared.steps.map { it.component })
        assertEquals(ToolStepState.Prepared, prepared.steps.single().state)
        assertFalse(logs.any { it.contains("setup_tools.py") || it.contains("nonexistent-python-for-proxy-check") })
    }

    @Test
    fun `bundled executable captures loopback HTTP and stops cooperatively`(@TempDir dir: Path) = runBlocking {
        val binary = BundledProxy.executable().absolutePath
        val port = ServerSocket(0).use { it.localPort }
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        origin.createContext("/capture") { exchange ->
            val bytes = "captured response".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        origin.start()
        val process = StreamingProcess.start(listOf(binary, "--confdir", dir.resolve("CA with spaces").toString(), "--port", port.toString()),
            mapOf("PYTHONHOME" to "nonexistent-python", "GOPATH" to "nonexistent-go"))
        val ready = CompletableDeferred<Unit>()
        val captured = CompletableDeferred<Unit>()
        val reader = launch {
            process.read({ line ->
                if (line.startsWith("DDH_HTTP_EVENT:")) {
                    val event = parseObject(line.substringAfter(':'))
                    if (event.text("kind") == "ready") ready.complete(Unit)
                    if (event.text("kind") == "response" && event.text("body") == "captured response") captured.complete(Unit)
                }
            }, { error(it) })
        }
        try {
            withTimeout(15000) { ready.await() }
            val client = HttpClient.newBuilder().proxy(ProxySelector.of(InetSocketAddress("127.0.0.1", port))).build()
            val response = withContext(Dispatchers.IO) {
                client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:${origin.address.port}/capture")).build(), HttpResponse.BodyHandlers.ofString())
            }
            assertEquals(200, response.statusCode())
            assertEquals("captured response", response.body())
            withTimeout(5000) { captured.await() }
            assertTrue(dir.resolve("CA with spaces/mitmproxy-ca-cert.cer").toFile().isFile)
            process.stop()
            withTimeout(5000) { reader.join() }
        } finally {
            process.stop(cooperative = false)
            reader.cancelAndJoin()
            origin.stop(0)
        }
    }
}
