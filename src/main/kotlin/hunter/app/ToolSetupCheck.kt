package hunter.app

import hunter.core.AppFiles
import hunter.core.HostPlatform
import hunter.core.Processes
import hunter.core.tr
import hunter.features.settings.Settings
import hunter.features.tools.SetupProgress
import hunter.features.tools.ToolInspector
import hunter.features.tools.ToolPolicy
import hunter.features.tools.ToolProvisioner
import hunter.features.tools.ToolStepState
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*

/** Explicit online probe. An optional tools directory retains the bundle for local use. */
fun checkToolSetup(tools: File? = null): Map<String, Any> {
    val temporaryRoot = File(System.getProperty("java.io.tmpdir")).canonicalFile
    val directory = Files.createTempDirectory("ddhc-tool-setup-check-").toFile().canonicalFile
    System.setProperty("droiddebughunter.dataDir", directory.path)
    try {
        AppFiles.extract()
        return runBlocking {
            var reportedBytes = false
            var reusedDownload = false
            val progress: (SetupProgress) -> Unit = {
                if (it.bytes > 0) reportedBytes = true
                if (it.phase == tr("Using cached download")) reusedDownload = true
                println(
                    "${it.phase}: ${it.detail}" +
                        if (it.fraction == null) "" else " · ${(it.fraction!! * 100).toInt()}%"
                )
            }
            var config =
                Settings(tools = (tools ?: File(directory, "tools with spaces")).absolutePath, autoRefresh = false)
            val preparation = ToolProvisioner.prepare(config, listOf("all"), progress, ::println)
            val failures = preparation.steps.filter { it.state != ToolStepState.Prepared }
                .associate { it.component to it.detail }.toMutableMap()
            config = preparation.config
            val cachedPackages = listOf("capture").filter { component ->
                preparation.steps.any { it.component == component && it.state == ToolStepState.Prepared }
            }
            val offlinePackages =
                if (cachedPackages.isEmpty()) emptyList()
                else {
                    val restored = ToolProvisioner.prepare(
                        config.copy(setup = config.setup.copy(offline = true)),
                        cachedPackages, progress, ::println,
                    )
                    restored.steps.filter { it.state != ToolStepState.Prepared }.forEach {
                        failures["offline-${it.component}"] = it.detail
                    }
                    restored.steps.filter { it.state == ToolStepState.Prepared }
                        .map { it.component }.filter { it in cachedPackages }
                }
            val findings = ToolInspector.inspect(config)
            val requiredIds = ToolPolicy.ids.filterNot { it in listOf("mitmproxy", "mitmproxyRs") } + "goproxy"
            requiredIds.forEach { id ->
                val finding = findings.first { it.id == id }
                if (finding.failed || finding.actual != config.setup.version(id) || finding.nativeDecoderError != null)
                    failures[id] = finding.summary
            }
            val abis = setOf("arm64", "arm", "x86_64", "x86")
            for (id in listOf("server", "gadget")) {
                val finding = findings.first { it.id == id }
                if (finding.failed || finding.abis != abis || finding.actual != config.setup.version("frida"))
                    failures[id] = finding.summary
            }
            val fileCheck = Processes.run(
                listOf(config.pythonCommand, "-u", File(AppFiles.runtime, "tool-setup/setup_tools.py").path,
                    "--action", "check", "--component", "frida", "--root", config.tools),
                config.environment(),
                30000,
            )
            if (fileCheck.code != 0) failures["files"] = fileCheck.text
            check(File(config.pythonCommand).canonicalFile.toPath().startsWith(File(config.tools).canonicalFile.toPath()))
            check(reportedBytes || tools != null && reusedDownload)
            mapOf(
                "javaHome" to System.getProperty("java.home"),
                "javaVersion" to System.getProperty("java.version"),
                "platform" to HostPlatform.current.key,
                "python" to findings.first { it.id == "python" }.actual.orEmpty(),
                "adb" to findings.first { it.id == "adb" }.actual.orEmpty(),
                "ready" to failures.isEmpty(),
                "offlinePackages" to offlinePackages,
                "failures" to failures,
                "components" to requiredIds.associateWith { id -> findings.first { it.id == id }.actual.orEmpty() },
                "fridaAbis" to abis.toList(),
                "toolsDirectory" to config.tools,
                "pythonExecutable" to config.pythonCommand,
                "privatePython" to true,
                "downloadProgress" to reportedBytes,
            )
        }
    } finally {
        require(
            directory.parentFile == temporaryRoot &&
                directory.name.startsWith("ddhc-tool-setup-check-")
        )
        directory.deleteRecursively()
    }
}
