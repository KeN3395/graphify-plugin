package graphify

import com.intellij.openapi.application.PathManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal object GraphifyRuntime {
    private val installLock = Mutex()
    private val engineProbe = "from importlib.metadata import version; " +
        "raise SystemExit(version('graphifyy') != '0.9.96')"
    private val pythonProbe = "import sys; raise SystemExit(not ((3, 11, 5) <= sys.version_info < (3, 15)))"

    suspend fun prepare(configured: String, requireOpenAi: Boolean = false, onProgress: (String) -> Unit = {}): Path = installLock.withLock {
        val probe = if (requireOpenAi) "from openai import OpenAI; $engineProbe" else engineProbe
        runInterruptible(Dispatchers.IO) {
            val selected = runCatching { Path.of(configured) }.getOrNull()
            if (selected != null && usable(selected, probe)) return@runInterruptible selected

            val storage = Path.of(PathManager.getSystemPath(), "graphify", "python")
            Files.createDirectories(storage)
            val runtime = Files.newDirectoryStream(storage, "env-*").use { entries ->
                entries.asSequence()
                    .filter { Files.isRegularFile(it.resolve(".ready")) }
                    .map { it.resolve("bin/python") }
                    .firstOrNull { usable(it, probe) }
            }
            if (runtime != null) return@runInterruptible runtime

            val candidates = buildList {
                if (selected != null) add(selected)
                val dirs = listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin")
                for (dir in dirs) for (minor in 14 downTo 11) add(Path.of(dir, "python3.$minor"))
                for (dir in dirs) add(Path.of(dir, "python3"))
            }
            val python = candidates.firstOrNull { usable(it, pythonProbe) }
                ?: error("Graphify требует Python 3.11.5–3.14. Укажите его в настройках.")
            val environment = Files.createTempDirectory(storage, "env-")
            val target = environment.resolve("bin/python")
            try {
                onProgress("Создание окружения Python…")
                check(run(listOf(python.toString(), "-I", "-m", "venv", environment.toString()), 120)) {
                    "Не удалось создать виртуальное окружение Python."
                }
                onProgress("Установка движка Graphify из PyPI…")
                check(run(listOf(target.toString(), "-I", "-m", "pip", "--isolated", "install",
                    "--index-url", "https://pypi.org/simple", "graphifyy[mcp,openai]==0.9.96"), 600)) {
                    "Не удалось установить Graphify из PyPI. Проверьте доступ к pypi.org."
                }
                check(usable(target, probe)) { "Установленное окружение Graphify не прошло проверку." }
                Files.createFile(environment.resolve(".ready"))
                target
            } catch (error: Exception) {
                environment.toFile().deleteRecursively()
                throw error
            }
        }
    }

    private fun usable(python: Path, probe: String): Boolean =
        python.isAbsolute && Files.isExecutable(python) &&
            run(listOf(python.toString(), "-I", "-c", probe), 10)

    private fun run(args: List<String>, timeout: Long): Boolean {
        val process = try {
            ProcessBuilder(args)
                .directory(Path.of(PathManager.getSystemPath()).toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (_: java.io.IOException) {
            return false
        }
        try {
            return process.waitFor(timeout, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            if (process.isAlive) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
            }
        }
    }
}
