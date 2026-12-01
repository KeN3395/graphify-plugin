package graphify

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

internal object GraphifyBootstrap {
    private const val UV_VERSION = "0.13.10"
    private const val MAX_ARCHIVE_BYTES = 64 * 1024 * 1024
    private val digests = mapOf(
        "aarch64-apple-darwin.tar.gz" to "e419bf07533bdbf48795fc793601c834dd79db57a8c49ce8e25cfe3a8639958d",
        "x86_64-apple-darwin.tar.gz" to "153e03197588204c04fc4c81cc4bafbfa4280222a385e4ee36a87aeec0ae63b4",
        "aarch64-unknown-linux-gnu.tar.gz" to "14590f644805a6234ffe071154340669e38137f38e60aa9629690119704107d2",
        "x86_64-unknown-linux-gnu.tar.gz" to "bf65ac1a0af10f92c522d91ac096c7c0a39657647b155577e7836c2cbbb4526c",
        "aarch64-pc-windows-msvc.zip" to "f223bcd3fa010174ffeeb885cc1d5334bb81388640c65baa5b8b42b47017337e",
        "x86_64-pc-windows-msvc.zip" to "297b3881fe1adfb922becc2c1613202abb41dc83ea5ff43d472aa087ca1f8683",
    )
    private val os = System.getProperty("os.name").lowercase(Locale.ROOT)
    val windows = os.startsWith("windows")
    val environmentPython = if (windows) "Scripts/python.exe" else "bin/python"

    fun uv(storage: Path, onProgress: (String) -> Unit): Path {
        val cpu = when (System.getProperty("os.arch")) {
            "aarch64", "arm64" -> "aarch64"
            "x86_64", "amd64" -> "x86_64"
            else -> error("Для этой архитектуры укажите установленный Python в настройках Graphify.")
        }
        val platform = when {
            windows -> "pc-windows-msvc.zip"
            os.startsWith("mac") -> "apple-darwin.tar.gz"
            os.startsWith("linux") -> "unknown-linux-gnu.tar.gz"
            else -> error("Для этой системы укажите установленный Python в настройках Graphify.")
        }
        val asset = "$cpu-$platform"
        val executable = if (windows) "uv.exe" else "uv"
        val target = storage.resolve("uv-$UV_VERSION-$executable")
        if (Files.isRegularFile(target) && Files.isExecutable(target)) return target
        onProgress("Загрузка установщика Python (uv) с GitHub…")
        val temporary = Files.createTempDirectory(storage, "uv-download-")
        try {
            val download = "https://github.com/astral-sh/uv/releases/download/$UV_VERSION/uv-$asset"
            val response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL).build()
                .send(HttpRequest.newBuilder(URI(download)).timeout(Duration.ofMinutes(2)).build(),
                    HttpResponse.BodyHandlers.ofInputStream())
            val archiveBytes = response.body().use {
                check(response.statusCode() == 200) { "GitHub не выдал установщик Python (HTTP ${response.statusCode()})." }
                it.readNBytes(MAX_ARCHIVE_BYTES + 1)
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(archiveBytes)
            check(archiveBytes.size <= MAX_ARCHIVE_BYTES && HexFormat.of().formatHex(digest) == digests.getValue(asset)) {
                "Контрольная сумма установщика Python не совпала."
            }
            val archive = Files.write(temporary.resolve("uv-$asset"), archiveBytes)
            val extracted = if (windows) {
                val binary = temporary.resolve(executable)
                ZipFile(archive.toFile()).use { zip ->
                    val entry = zip.getEntry(executable) ?: error("В архиве нет установщика Python.")
                    zip.getInputStream(entry).use { Files.copy(it, binary) }
                }
                binary
            } else {
                check(run(listOf("tar", "-xzf", archive.toString(), "-C", temporary.toString()), temporary, 60)) {
                    "Не удалось распаковать установщик Python. Проверьте доступность tar."
                }
                temporary.resolve("uv-${asset.removeSuffix(".tar.gz")}/$executable")
            }
            check(Files.isExecutable(extracted) && run(listOf(extracted.toString(), "--version"), temporary, 10)) {
                "Установщик Python не запускается в этой системе."
            }
            Files.move(extracted, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            return target
        } catch (error: java.io.IOException) {
            throw IllegalStateException("Не удалось загрузить установщик Python. Проверьте доступ к GitHub и прокси.", error)
        } finally {
            temporary.toFile().deleteRecursively()
        }
    }

    suspend fun gitIssue(projectRoot: Path, scanRoots: List<String>): String? = runInterruptible(Dispatchers.IO) {
        if (!run(listOf("git", "--version"), projectRoot, 10))
            return@runInterruptible "Git недоступен. Установите Git, перезапустите PhpStorm и снова откройте мастер."
        val root = projectRoot.toRealPath()
        val repo = root.takeIf { Files.exists(it.resolve(".git")) } ?: scanRoots.map { entry ->
            val path = runCatching { root.resolve(entry).toRealPath() }.getOrNull()
            generateSequence(path) { it.parent }.takeWhile { it.startsWith(root) }
                .firstOrNull { Files.isDirectory(it) && Files.exists(it.resolve(".git")) }
        }.distinct().singleOrNull()
        if (repo == null)
            return@runInterruptible "В корне проекта Git не найден. Выберите в области индексации папки одного вложенного Git-репозитория."
        if (!run(listOf("git", "rev-parse", "--verify", "HEAD"), repo, 10))
            return@runInterruptible "Для репозитория ${repo.fileName} нужен первый коммит."
        null
    }

    fun run(args: List<String>, directory: Path, timeout: Long, environment: Map<String, String> = emptyMap()): Boolean {
        val process = try {
            ProcessBuilder(args).directory(directory.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .apply {
                    environment().keys.removeIf { it.startsWith("UV_") || it.startsWith("OPENAI_") || it == "PYTHONPATH" }
                    environment().putAll(environment)
                }.start()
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
