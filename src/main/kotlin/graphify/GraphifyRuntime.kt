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
    private const val SUPPORTED_PYTHON = ">=3.11.5,<3.15"
    private const val PYTHON_PROBE = "import sys; assert (3, 11, 5) <= sys.version_info < (3, 15)"
    private const val ENGINE_PROBE = "$PYTHON_PROBE; from importlib.metadata import version; assert version('graphifyy') == '0.9.96'"
    private const val FULL_PROBE = "$ENGINE_PROBE; from openai import OpenAI; import mcp, pypdf"

    suspend fun prepare(configured: String, requireOpenAi: Boolean = false, onProgress: (String) -> Unit = {}): Path = installLock.withLock {
        val probe = if (requireOpenAi) FULL_PROBE else ENGINE_PROBE
        runInterruptible(Dispatchers.IO) {
            val selected = runCatching { Path.of(configured) }.getOrNull()
            if (selected != null && usable(selected, probe)) return@runInterruptible selected

            val storage = storage()
            Files.createDirectories(storage)
            readyPython(storage, probe)?.let { return@runInterruptible it }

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
        val selected = runCatching { Path.of(configured) }.getOrNull()
        val python = selected?.takeIf { usable(it, FULL_PROBE) }
            ?: readyPython(storage(), FULL_PROBE)
            ?: return@runInterruptible "Рабочее окружение Graphify не найдено. Плагин установит совместимый Python 3.11.5–3.14 и Graphify."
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

    private fun usable(python: Path, probe: String): Boolean =
        python.isAbsolute && Files.isExecutable(python) &&
            run(listOf(python.toString(), "-I", "-c", probe), Path.of(PathManager.getSystemPath()), 10)

    private fun run(args: List<String>, directory: Path, timeout: Long) =
        GraphifyBootstrap.run(args, directory, timeout)
}
