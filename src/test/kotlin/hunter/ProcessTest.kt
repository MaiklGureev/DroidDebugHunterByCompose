package hunter

import hunter.core.HostPlatform
import hunter.core.Processes
import hunter.core.StreamingProcess
import hunter.core.flag
import hunter.core.json
import hunter.core.parseObject
import hunter.core.text
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.jupiter.api.io.TempDir

object ProcessFixture {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args[0]) {
            "flood" -> {
                repeat(20000) {
                    println("stdout-$it")
                    System.err.println("stderr-$it")
                }
                println("Юникод ✓")
            }
            "sleep" -> {
                File(args[1]).writeText(ProcessHandle.current().pid().toString())
                Thread.sleep(120000)
            }
            "shared-daemon-client" -> {
                val child = ProcessBuilder(args.drop(2))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                val pids = File(args[1])
                val pending = File(pids.parentFile, "pids.pending")
                pending.writeText("${ProcessHandle.current().pid()}\n${child.pid()}\n")
                check(pending.renameTo(pids))
                Thread.sleep(120000)
            }
            "stop" -> {
                println("ready")
                System.out.flush()
                readlnOrNull()
                println("stopped")
            }
            "exit-with-inherited-pipes" -> {
                val child = ProcessBuilder(args.drop(2)).inheritIO().start()
                File(args[1]).writeText(child.pid().toString())
                println("parent final output · Юникод ✓")
                System.err.println("parent final error")
            }
            "exit" -> {
                System.err.println("fixture failure")
                kotlin.system.exitProcess(7)
            }
            "short-output" -> {
                print("device\n27042\nЮникод ✓")
                System.err.print("final stderr ✓")
            }
        }
    }
}

class ProcessTest {
    @Test
    fun `short commands preserve final stdout and stderr across repeated exits`() = runBlocking {
        repeat(30) {
            val result = Processes.run(command("short-output"), timeoutMs = 10000)
            assertEquals(0, result.code)
            assertEquals("device\n27042\nЮникод ✓", result.output)
            assertEquals("final stderr ✓", result.error)
        }
    }
    @Test
    fun `runtime check selects a device and shuts down without touching user data`(
        @TempDir directory: Path
    ) = runBlocking {
        val sentinel =
            directory.resolve("settings.properties").toFile().apply { writeText("sentinel") }
        val report = directory.resolve("report.json").toFile()
        val result =
            Processes.run(
                listOf(
                    File(
                            System.getProperty("java.home"),
                            "bin/${HostPlatform.current.executable("java")}",
                        )
                        .absolutePath,
                    "-Djava.awt.headless=true",
                    "-Ddroiddebughunter.dataDir=${directory.toAbsolutePath()}",
                    "-cp",
                    System.getProperty("test.runtimeClasspath"),
                    "MainKt",
                    "--runtime-check",
                    report.absolutePath,
                ),
                timeoutMs = 30000,
            )
        assertEquals(0, result.code, result.text)
        val data = parseObject(report.readText())
        assertTrue(data.flag("deviceSelection"))
        assertTrue(data.flag("shutdown"))
        assertTrue(data.flag("languagePersistence"))
        assertTrue(data.text("applicationSource").isNotBlank())
        assertEquals("sentinel", sentinel.readText())
    }

    private fun command(vararg args: String) =
        listOf(
            File(System.getProperty("java.home"), "bin/${HostPlatform.current.executable("java")}")
                .absolutePath,
            "-Dfile.encoding=UTF-8",
            "-cp",
            System.getProperty("test.runtimeClasspath"),
            "hunter.ProcessFixture",
        ) + args

    @Test
    fun `drains stdout and stderr concurrently without deadlock`() = runBlocking {
        val r = Processes.run(command("flood"), timeoutMs = 15000)
        assertEquals(0, r.code)
        assertTrue(r.output.contains("stdout-19999"))
        assertTrue(r.error.contains("stderr-19999"))
        assertTrue(r.output.contains("Юникод ✓"))
    }

    @Test
    fun `exited client returns final output even when a shared child keeps its pipes open`(@TempDir directory: Path) = runBlocking {
        val childPid = directory.resolve("child-pid.txt").toFile()
        val childReady = directory.resolve("child-ready.txt").toFile()
        try {
            val result = Processes.run(
                command("exit-with-inherited-pipes", childPid.path, *command("sleep", childReady.path).toTypedArray()),
                timeoutMs = 6000, terminateDescendants = false,
            )
            assertEquals(0, result.code, result.text)
            assertContains(result.output, "parent final output · Юникод ✓")
            assertContains(result.error, "parent final error")
            assertTrue(ProcessHandle.of(childPid.readText().toLong()).map { it.isAlive }.orElse(false))
        } finally {
            if (childPid.isFile) ProcessHandle.of(childPid.readText().toLong()).ifPresent {
                it.destroyForcibly()
                it.onExit().get(5, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    fun `nonzero exit preserves error`() = runBlocking {
        val r = Processes.run(command("exit"))
        assertEquals(7, r.code)
        assertFailsWith<IllegalStateException> { r.requireSuccess() }
        assertTrue(r.text.contains("fixture failure"))
    }

    @Test
    fun `streaming client drains final lines without waiting for inherited pipe handles`(@TempDir directory: Path) = runBlocking {
        val childPid = directory.resolve("child-pid.txt").toFile()
        val childReady = directory.resolve("child-ready.txt").toFile()
        val stream = StreamingProcess.start(
            command("exit-with-inherited-pipes", childPid.path, *command("sleep", childReady.path).toTypedArray()),
            terminateDescendants = false,
        )
        val stdout = mutableListOf<String>()
        val stderr = mutableListOf<String>()
        try {
            val code = withTimeout(6000) { stream.read({ stdout += it }, { stderr += it }) }
            assertEquals(0, code)
            assertEquals(listOf("parent final output · Юникод ✓"), stdout)
            assertEquals(listOf("parent final error"), stderr)
            assertTrue(ProcessHandle.of(childPid.readText().toLong()).map { it.isAlive }.orElse(false))
        } finally {
            if (childPid.isFile) ProcessHandle.of(childPid.readText().toLong()).ifPresent {
                it.destroyForcibly()
                it.onExit().get(5, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    fun `timeout kills owned process and returns promptly`() = runBlocking {
        val file = File.createTempFile("ddhc-pid", ".txt").apply { deleteOnExit() }
        val start = System.nanoTime()
        assertFailsWith<TimeoutCancellationException> {
            Processes.run(command("sleep", file.absolutePath), timeoutMs = 1800)
        }
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 8)
        val pid = file.readText().toLong()
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
    }

    @Test
    fun `coroutine cancellation reaps subprocess`() = runBlocking {
        val file = File.createTempFile("ddhc-cancel", ".txt").apply { deleteOnExit() }
        val job =
            launch(Dispatchers.Default) {
                Processes.run(command("sleep", file.absolutePath), timeoutMs = 30000)
            }
        withTimeout(10000) { while (file.length() == 0L) delay(30) }
        val pid = file.readText().toLong()
        withTimeout(6000) { job.cancelAndJoin() }
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
    }

    @Test
    fun `cancelling an adb-like client preserves the shared daemon`(@TempDir directory: Path) = runBlocking {
        val pids = directory.resolve("pids.txt").toFile()
        val daemonReady = directory.resolve("daemon.txt").toFile()
        val task = launch(Dispatchers.Default) {
            Processes.run(
                command("shared-daemon-client", pids.path, *command("sleep", daemonReady.path).toTypedArray()),
                terminateDescendants = false,
            )
        }
        try {
            withTimeout(10000) { while (!pids.isFile || daemonReady.length() == 0L) delay(30) }
            val (client, daemon) = pids.readLines().map(String::toLong)
            withTimeout(6000) { task.cancelAndJoin() }
            assertFalse(ProcessHandle.of(client).map { it.isAlive }.orElse(false))
            assertTrue(ProcessHandle.of(daemon).map { it.isAlive }.orElse(false))
        } finally {
            task.cancelAndJoin()
            if (pids.isFile) ProcessHandle.of(pids.readLines().last().toLong()).ifPresent { it.destroyForcibly() }
        }
    }

    @Test
    fun `cancelling streaming reader unblocks its process pipes`() = runBlocking {
        val file = File.createTempFile("ddhc-stream-cancel", ".txt").apply { deleteOnExit() }
        val stream = StreamingProcess.start(command("sleep", file.absolutePath))
        val reader = launch(Dispatchers.Default) { stream.read({}, {}) }
        withTimeout(10000) { while (file.length() == 0L) delay(30) }
        val pid = file.readText().toLong()
        withTimeout(6000) { reader.cancelAndJoin() }
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
    }

    @Test
    fun `streaming helper stops cooperatively and drains final line`() = runBlocking {
        val stream = StreamingProcess.start(command("stop"))
        val ready = CompletableDeferred<Unit>()
        val lines = mutableListOf<String>()
        val reader = async {
            stream.read(
                {
                    lines += it
                    if (it == "ready") ready.complete(Unit)
                },
                {},
            )
        }
        withTimeout(10000) { ready.await() }
        stream.stop()
        assertEquals(0, withTimeout(5000) { reader.await() })
        assertEquals(listOf("ready", "stopped"), lines)
    }
}
