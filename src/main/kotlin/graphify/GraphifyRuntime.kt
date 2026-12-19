package graphify

import com.intellij.openapi.application.PathManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files
import java.nio.file.Path

internal class GraphifyRuntimeMissing : IllegalStateException(
    "Совместимое окружение Python с Graphify не найдено."
)

internal object GraphifyRuntime {
    private val installLock = Mutex()
    private const val SUPPORTED_PYTHON = ">=3.11.5,<3.15"
    private const val PYTHON_PROBE = "import sys; assert (3, 11, 5) <= sys.version_info < (3, 15)"
    private const val ENGINE_PROBE = "$PYTHON_PROBE; from importlib.metadata import version; assert version('graphifyy') == '0.9.96'"
    private const val PROVIDER_PROBE = "$ENGINE_PROBE; from openai import OpenAI"
    private const val FULL_PROBE = "$PROVIDER_PROBE; import mcp, pypdf"

    suspend fun find(configured: String, requireOpenAi: Boolean = false): Path? =
        runInterruptible(Dispatchers.IO) {
            findExisting(configured, if (requireOpenAi) PROVIDER_PROBE else ENGINE_PROBE)
        }

    suspend fun prepare(configured: String, requireOpenAi: Boolean = false, onProgress: (String) -> Unit = {}): Path = installLock.withLock {
        val probe = if (requireOpenAi) FULL_PROBE else ENGINE_PROBE
        runInterruptible(Dispatchers.IO) {
            findExisting(configured, probe)?.let { return@runInterruptible it }

            val storage = storage()
            Files.createDirectories(storage)
            val system = Path.of(PathManager.getSystemPath())
            val environment = Files.createTempDirectory(storage, "env-")
            val target = environment.resolve(GraphifyBootstrap.environmentPython)
            try {
                val uv = GraphifyBootstrap.uv(storage, onProgress).toString()
                val uvEnvironment = mapOf(
                    "UV_PYTHON_INSTALL_DIR" to storage.resolve("managed").toString(),
                    "UV_CACHE_DIR" to storage.resolve("uv-cache").toString(),
                )
                onProgress("Поиск совместимого Python и создание окружения Graphify…")
                check(GraphifyBootstrap.run(listOf(uv, "--no-config", "venv", "--managed-python",
                    "--python", SUPPORTED_PYTHON, environment.toString()), system, 600, uvEnvironment)) {
                    "Не удалось подготовить совместимый Python. Проверьте доступ к GitHub и прокси."
                }
                onProgress("Установка движка Graphify из PyPI…")
                check(GraphifyBootstrap.run(listOf(uv, "--no-config", "pip", "install", "--python",
                    target.toString(), "--default-index", "https://pypi.org/simple", PACKAGES),
                    system, 600, uvEnvironment)) { PACKAGE_ERROR }
                check(usable(target, FULL_PROBE)) {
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
        val python = findExisting(configured, FULL_PROBE)
            ?: return@runInterruptible "Рабочее окружение Graphify не найдено. Мастер установит совместимый Python 3.11.5–3.14 и Graphify."
        buildString {
            appendLine("Подходящий Python: $python")
            appendLine("Graphify 0.9.96: готов")
            for ((name, probe) in mapOf(
                "OpenAI SDK" to "from openai import OpenAI", "MCP" to "import mcp",
                "Поддержка PDF" to "import pypdf", "Экспорт SVG (дополнительно)" to "import matplotlib",
            )) appendLine("$name: ${if (usable(python, probe)) "доступно" else "не установлено"}")
        }.trimEnd()
    }

    private const val PACKAGES = "graphifyy[mcp,openai,pdf]==0.9.96"
    private const val PACKAGE_ERROR = "Не удалось установить Graphify из PyPI. Проверьте доступ к pypi.org."

    private fun storage() = Path.of(PathManager.getSystemPath(), "graphify", "python")

    private fun readyPython(storage: Path, probe: String): Path? {
        if (!Files.isDirectory(storage)) return null
        return Files.newDirectoryStream(storage, "env-*").use { entries ->
            entries.asSequence()
                .filter { Files.isRegularFile(it.resolve(".ready")) }
                .map { it.resolve(GraphifyBootstrap.environmentPython) }
                .firstOrNull { usable(it, probe) }
        }
    }

    private fun findExisting(configured: String, probe: String): Path? {
        val selected = runCatching { Path.of(configured) }.getOrNull()
        if (selected != null && usable(selected, probe)) return selected
        readyPython(storage(), probe)?.let { return it }

        val pathDirs = System.getenv("PATH").orEmpty().split(java.io.File.pathSeparatorChar)
        val standardDirs = if (GraphifyBootstrap.windows) emptyList() else listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin")
        val directories = (pathDirs + standardDirs).filter(String::isNotBlank).distinct()
            .mapNotNull { runCatching { Path.of(it) }.getOrNull() }
            .filterNot { GraphifyBootstrap.windows && it.endsWith("WindowsApps") }
        val names = if (GraphifyBootstrap.windows) listOf("python.exe", "python3.exe")
            else (14 downTo 11).map { "python3.$it" } + "python3"
        return names.asSequence().flatMap { name -> directories.asSequence().map { it.resolve(name) } }
            .firstOrNull { usable(it, probe) }
    }

    private fun usable(python: Path, probe: String): Boolean =
        python.isAbsolute && Files.isExecutable(python) &&
            run(listOf(python.toString(), "-I", "-c", probe), Path.of(PathManager.getSystemPath()), 10)

    private fun run(args: List<String>, directory: Path, timeout: Long) =
        GraphifyBootstrap.run(args, directory, timeout)
}
