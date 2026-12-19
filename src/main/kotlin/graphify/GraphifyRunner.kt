package graphify

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.project.Project
import com.intellij.openapi.components.service
import com.intellij.openapi.application.EDT
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal fun providerCredentials(project: Project, endpoint: String) =
    CredentialAttributes("Graphify Qwen", "${project.locationHash}:$endpoint")

internal object GraphifyRunner {
    suspend fun execute(
        project: Project,
        root: Path,
        out: Path,
        settings: GraphifySettings.Values,
        operation: String,
        data: JsonObject?,
        draftToken: String? = null,
        onProgress: ((String) -> Unit)? = null,
    ): JsonObject {
        val needsProvider = operation in setOf("update-docs", "label-report")
        val python = GraphifyRuntime.find(settings.pythonPath, requireOpenAi = needsProvider) ?: run {
            withContext(Dispatchers.EDT) {
                project.service<GraphifyProject>().offerRuntimeWizard()
            }
            throw GraphifyRuntimeMissing()
        }
        if (python.toString() != settings.pythonPath) {
            project.service<GraphifySettings>().replacePythonPath(settings.pythonPath, python.toString())
        }
        return runInterruptible(Dispatchers.IO) {
            val temp = Files.createTempDirectory("graphify-runner-")
            try {
                for (name in listOf("runner.py", "status.py", "provider.py", "agent_rules.py", "graphify_skill.md", "skill_release.py")) {
                    javaClass.getResourceAsStream("/engine/$name")!!.use { Files.copy(it, temp.resolve(name)) }
                }
                val output = temp.resolve("result.json")
                val input = temp.resolve("request.json")
                Files.writeString(input, data?.toString().orEmpty())
                val builder = ProcessBuilder(
                    python.toString(), "-E", temp.resolve("runner.py").toString(), operation,
                    "--root", root.toString(), "--out", out.toString(), "--keep-backups", settings.backupRetention,
                ).directory(root.toFile())
                    .redirectInput(input.toFile())
                    .redirectOutput(output.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                val progress = temp.resolve("progress")
                if (onProgress != null) builder.command().addAll(listOf("--progress-file", progress.toString()))
                val environment = builder.environment()
                environment.keys.removeIf { it.startsWith("OPENAI_") || it.startsWith("GRAPHIFY_") || it == "PYTHONPATH" }
                if (operation in setOf("update-docs", "test-provider", "provider-models", "label-report", "document-queue", "update-code", "rebuild", "initialize", "setup-project", "recluster") && settings.providerUrl.isNotBlank()) {
                    environment["OPENAI_BASE_URL"] = settings.providerUrl
                    environment["OPENAI_MODEL"] = settings.providerModel
                    environment["GRAPHIFY_API_TIMEOUT"] = settings.providerTimeout
                    environment["GRAPHIFY_CONCURRENCY"] = settings.providerConcurrency
                    environment["GRAPHIFY_MAX_RETRIES"] = "0"
                    if (operation in setOf("update-docs", "test-provider", "provider-models", "label-report")) {
                        (draftToken ?: PasswordSafe.instance.getPassword(providerCredentials(project, settings.providerUrl)))?.let {
                            environment["OPENAI_API_KEY"] = it
                        }
                    }
                }
                val process = builder.start()
                try {
                    if (onProgress == null) {
                        check(process.waitFor(30, TimeUnit.MINUTES)) { "timeout" }
                    } else {
                        val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(30)
                        var lastStage = ""
                        while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                            check(operation == "update-docs" || System.nanoTime() < deadline) { "timeout" }
                            val stage = if (Files.exists(progress)) Files.readString(progress) else ""
                            if (stage.isNotEmpty() && stage != lastStage) {
                                lastStage = stage
                                onProgress(stage)
                            }
                        }
                    }
                    check(Files.size(output) <= 1_000_000) { "oversized result" }
                    val result = Files.newBufferedReader(output).use { JsonParser.parseReader(it).asJsonObject }
                    check(result["protocol"]?.asInt == 1) { "unknown runner protocol" }
                    result
                } finally {
                    if (process.isAlive) {
                        process.destroy()
                        if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
                    }
                }
            } finally {
                temp.toFile().deleteRecursively()
            }
        }
    }
}
