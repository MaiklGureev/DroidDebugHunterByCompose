package hunter

import hunter.core.HostPlatform
import hunter.core.Processes
import hunter.core.ToolResolver
import hunter.core.parseObject
import hunter.core.text
import hunter.features.settings.Settings
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue

class FridaProbeTest {
    private fun settings(): Settings {
        val tools = File("desktop-resources/${HostPlatform.current.key}/tools").absoluteFile
        val python = ToolResolver.localPython(tools)
        assumeTrue(python?.isFile == true && File(tools, "frida-python/frida").isDirectory,
            "Optional local Frida bundle is not prepared")
        return Settings(tools = tools.path, python = python!!.path, autoRefresh = false)
    }

    private suspend fun probe(settings: Settings, port: Int) = Processes.run(
            listOf(settings.pythonCommand, "-u", File("src/main/resources/runtime/agents/frida_probe.py").absolutePath,
                "127.0.0.1:$port"),
            settings.environment("capture"), timeoutMs = 12000,
        )

    @Test
    fun `Frida probe returns JSON and closes its native resources when server is absent`() = runBlocking {
        val config = settings()
        val port = ServerSocket(0).use { it.localPort }
        val result = probe(config, port)
        assertEquals(0, result.code, result.text)
        assertTrue(parseObject(result.output).text("error") in setOf("ServerNotRunningError", "TransportError", "ProbeTimeout"), result.text)
    }

    @Test
    fun `native Frida handshake deadline handles a server that accepts but never replies`() = runBlocking {
        val config = settings()
        ServerSocket(0).use { listener ->
            val stop = CountDownLatch(1)
            val server = thread(isDaemon = true, name = "frida-silent-server") {
                try {
                    listener.accept().use { stop.await(15, TimeUnit.SECONDS) }
                } catch (_: java.io.IOException) { /* Closing the listener cancels an unaccepted connection. */ }
            }
            try {
                val result = probe(config, listener.localPort)
                assertEquals(0, result.code, result.text)
                assertEquals("ProbeTimeout", parseObject(result.output).text("error"), result.text)
            } finally {
                stop.countDown()
                listener.close()
                server.join(2000)
            }
        }
    }
}
