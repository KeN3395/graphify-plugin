package graphify

import com.intellij.openapi.application.PathManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files
import java.nio.file.Path

internal object GraphifyRuntime {
    private val installLock = Mutex()
    private val engineProbe = "from importlib.metadata import version; " +
        "raise SystemExit(version('graphifyy') != '0.9.96')"
    private val pythonProbe = "import sys; raise SystemExit(not ((3, 11, 5) <= sys.version_info < (3, 15)))"

    suspend fun prepare(configured: String, requireOpenAi: Boolean = false, onProgress: (String) -> Unit = {}): Path = installLock.withLock {
        val probe = if (requireOpenAi) "from openai import OpenAI; import mcp, pypdf; $engineProbe" else engineProbe
        runInterruptible(Dispatchers.IO) {
            val selected = runCatching { Path.of(configured) }.getOrNull()
            if (selected != null && usable(selected, probe)) return@runInterruptible selected

            val storage = Path.of(PathManager.getSystemPath(), "graphify", "python")
            Files.createDirectories(storage)
            val runtime = Files.newDirectoryStream(storage, "env-*").use { entries ->
                entries.asSequence()
                    .filter { Files.isRegularFile(it.resolve(".ready")) }
                    .map { it.resolve(GraphifyBootstrap.environmentPython) }
                    .firstOrNull { usable(it, probe) }
            }
            if (runtime != null) return@runInterruptible runtime

            val system = Path.of(PathManager.getSystemPath())
            val python = candidates(selected).firstOrNull { usable(it, pythonProbe) }
            val environment = Files.createTempDirectory(storage, "env-")
            val target = environment.resolve(GraphifyBootstrap.environmentPython)
            try {
                // Prefer a normal venv when the existing Python includes venv and pip.
                if (python != null) onProgress("Создание отдельного окружения Python…")
                val existingVenv = python != null && run(listOf(python.toString(), "-I", "-m", "venv",
                    environment.toString()), system, 120) &&
                    run(listOf(target.toString(), "-I", "-m", "pip", "--version"), system, 10)
                onProgress("Установка движка Graphify из PyPI…")
                if (existingVenv) {
                    check(run(listOf(target.toString(), "-I", "-m", "pip", "--isolated", "install",
                        "--index-url", "https://pypi.org/simple", PACKAGES), system, 600)) { PACKAGE_ERROR }
                } else {
                    val uv = GraphifyBootstrap.uv(storage, onProgress).toString()
                    val uvEnvironment = mapOf(
                        "UV_PYTHON_INSTALL_DIR" to storage.resolve("managed").toString(),
                        "UV_CACHE_DIR" to storage.resolve("uv-cache").toString(),
                    )
                    environment.toFile().deleteRecursively()
                    onProgress("Установка Python 3.13 и создание окружения…")
                    check(GraphifyBootstrap.run(listOf(uv, "--no-config", "venv", "--managed-python",
                        "--python", "3.13", environment.toString()), system, 600, uvEnvironment)) {
                        "Не удалось установить Python 3.13. Проверьте доступ к GitHub и прокси."
                    }
                    onProgress("Установка движка Graphify из PyPI…")
                    check(GraphifyBootstrap.run(listOf(uv, "--no-config", "pip", "install", "--python",
                        target.toString(), "--default-index", "https://pypi.org/simple", PACKAGES),
                        system, 600, uvEnvironment)) { PACKAGE_ERROR }
                }
                check(usable(target, engineProbe + "; from openai import OpenAI; import mcp, pypdf")) {
                    "Установленное окружение Graphify не прошло проверку компонентов."
                }
                Files.createFile(environment.resolve(".ready"))
                target
            } catch (error: Exception) {
                environment.toFile().deleteRecursively()
                throw error
            }
        }
    }

    suspend fun inspect(configured: String): String = runInterruptible(Dispatchers.IO) {
        val selected = runCatching { Path.of(configured) }.getOrNull()
        val python = candidates(selected).firstOrNull { usable(it, pythonProbe) }
            ?: return@runInterruptible "Python 3.11.5–3.14 не найден. Мастер установит Python 3.13 и Graphify."
        buildString {
            appendLine("Подходящий Python: $python")
            appendLine(if (usable(python, engineProbe)) "Graphify 0.9.96: готов"
                else "Graphify 0.9.96: будет установлен в отдельное окружение")
            for ((name, probe) in mapOf(
                "OpenAI SDK" to "from openai import OpenAI", "MCP" to "import mcp",
                "Поддержка PDF" to "import pypdf", "Экспорт SVG (дополнительно)" to "import matplotlib",
            )) appendLine("$name: ${if (usable(python, probe)) "доступно" else "не установлено"}")
        }.trimEnd()
    }

    private const val PACKAGES = "graphifyy[mcp,openai,pdf]==0.9.96"
    private const val PACKAGE_ERROR = "Не удалось установить Graphify из PyPI. Проверьте доступ к pypi.org."

    private fun candidates(selected: Path?) = sequence {
        if (selected != null) yield(selected)
        val pathDirs = System.getenv("PATH").orEmpty().split(java.io.File.pathSeparatorChar)
        val standardDirs = if (GraphifyBootstrap.windows) emptyList() else listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin")
        val names = if (GraphifyBootstrap.windows) listOf("python.exe", "python3.exe")
            else (14 downTo 11).map { "python3.$it" } + "python3"
        for (directory in (pathDirs + standardDirs).filter(String::isNotBlank).distinct()) {
            val path = runCatching { Path.of(directory) }.getOrNull() ?: continue
            if (GraphifyBootstrap.windows && path.endsWith("WindowsApps")) continue
            for (name in names) yield(path.resolve(name))
        }
    }

    private fun usable(python: Path, probe: String): Boolean =
        python.isAbsolute && Files.isExecutable(python) &&
            run(listOf(python.toString(), "-I", "-c", probe), Path.of(PathManager.getSystemPath()), 10)

    private fun run(args: List<String>, directory: Path, timeout: Long) =
        GraphifyBootstrap.run(args, directory, timeout)
}
