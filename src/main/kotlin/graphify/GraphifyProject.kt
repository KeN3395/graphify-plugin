package graphify

import com.google.gson.JsonParser
import com.google.gson.JsonObject
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.ui.Messages
import kotlinx.coroutines.Job
import com.intellij.ide.lightEdit.LightEdit
import com.intellij.ide.impl.isTrusted
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import kotlinx.coroutines.channels.Channel
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.WelcomeScreenProjectProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal enum class IndexAction(val label: String, val operation: String?) {
    UPDATE("Обновить индекс", "update-code"),
    REBUILD("Переиндексировать", "rebuild"),
    DOCS("Обновить документацию", "update-docs"),
    SETUP("Создать индекс", null),
}

internal data class GraphifySnapshot(
    val status: String,
    val report: String = "",
    val log: String = "",
    val notificationKey: String? = null,
    val canUpdateCode: Boolean = false,
    val indexMissing: Boolean = false,
    val indexSeen: Boolean = false,
    val action: IndexAction? = null,
    val documentQueue: DocumentQueueView = DocumentQueueView(),
    val autoUpdateEnabled: Boolean = false,
    val loggedAutomaticAttempt: AutoIndexAttempt? = null,
    val gitState: String? = null,
    val head: String? = null,
)

internal data class QueuedDocument(val path: String, val size: Long?, val status: String, val error: String?)
internal data class DocumentQueueView(val summary: String = "", val files: List<QueuedDocument> = emptyList())

internal data class AutoIndexAttempt(
    val id: String,
    val head: String?,
    val started: java.time.Instant = java.time.Instant.now(),
    val result: String? = null,
    val waitingToRetry: Boolean = false,
)

@Service(Service.Level.PROJECT)
internal class GraphifyProject(private val project: Project, private val scope: CoroutineScope) {
    private val mutableState = MutableStateFlow(GraphifySnapshot("Проверяю индекс…"))
    val state = mutableState.asStateFlow()
    private val refreshLock = Mutex()
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)
    private var credentialJob: Job? = null
    private var notification: Notification? = null
    private var lastKey: String? = null
    private var setupOffered = false
    private var setupHint: Notification? = null
    private var autoAttempt: String? = null
    private val automaticAttempt = MutableStateFlow<AutoIndexAttempt?>(null)
    val lastAutomaticAttempt = automaticAttempt.asStateFlow()
    private var autoRetryAfter: Long? = null
    private var operationJob: Job? = null
    private val operationText = MutableStateFlow("")
    val operationStatus = operationText.asStateFlow()
    private val operationRunning = MutableStateFlow(false)
    val busy = operationRunning.asStateFlow()
    var documentsRunning = false
        private set

    fun runIndexAction(action: IndexAction) {
        when (action) {
            IndexAction.SETUP -> showGraphifySetup(project, this)
            IndexAction.REBUILD -> run("scope-preview", resultAction = { preview ->
                if (showGraphifyScopePreview(project, preview, rebuilding = true)) run("rebuild")
            })
            else -> action.operation?.let { run(it) }
        }
    }

    fun storeToken(endpoint: String, token: String?, completed: (Boolean) -> Unit) {
        if (endpoint.isBlank()) return
        val previous = credentialJob
        credentialJob = scope.launch(Dispatchers.EDT) {
            previous?.join()
            val stored = withContext(Dispatchers.IO) {
                runCatching { PasswordSafe.instance.setPassword(providerCredentials(project, endpoint), token) }.isSuccess
            }
            completed(stored)
        }
    }

    fun checkSavedToken(endpoint: String, completed: (Boolean?) -> Unit) {
        scope.launch(Dispatchers.EDT) {
            credentialJob?.join()
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    !PasswordSafe.instance.getPassword(providerCredentials(project, endpoint)).isNullOrEmpty()
                }.getOrNull()
            }
            completed(saved)
        }
    }

    fun checkProvider(config: GraphifySettings.Values, token: String?, operation: String,
                      completed: (JsonObject) -> Unit) {
        val root = project.basePath?.let(Path::of)
        val out = root?.let { project.service<GraphifySettings>().indexPath(it) }
        if (!project.isTrusted() || root == null || out == null) {
            completed(JsonObject().apply { addProperty("error", "Недоступно для этого проекта") })
            return
        }
        scope.launch(Dispatchers.EDT) {
            val result = try {
                credentialJob?.join()
                GraphifyRunner.execute(project, root, out, config, operation, null, token)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                JsonObject().apply { addProperty("error", "Проверьте путь к Python") }
            }
            completed(result)
        }
    }

    fun inspectRuntime(completed: (String) -> Unit) {
        if (!project.isTrusted()) return
        val settings = project.service<GraphifySettings>()
        scope.launch(Dispatchers.EDT) {
            val status = GraphifyRuntime.inspect(settings.pythonPath)
            val gitStatus = project.basePath?.let {
                val root = Path.of(it)
                val entries = withContext(Dispatchers.IO) {
                    val scopeFile = settings.indexPath(root)?.resolve("scope.json")
                    runCatching {
                        if (scopeFile == null) null else JsonParser.parseString(Files.readString(scopeFile))
                            .asJsonObject.getAsJsonArray("include_roots").map { entry -> entry.asString }
                    }.getOrNull() ?: listOf(".")
                }
                GraphifyBootstrap.gitIssue(root, entries)
            }
            completed(listOf(status, gitStatus ?: "Git: доступен, первый коммит найден.").joinToString("\n\n"))
        }
    }

    private var runtimeWarning: Notification? = null

    fun offerRuntimeWizard() {
        if (runtimeWarning?.isExpired == false) return
        runtimeWarning = NotificationGroupManager.getInstance().getNotificationGroup("Graphify")
            .createNotification("Graphify: окружение Python недоступно",
                "Выберите рабочее окружение в настройках или подготовьте его мастером.", NotificationType.ERROR)
            .addAction(NotificationAction.createSimpleExpiring("Открыть мастер окружения") {
                inspectRuntime { status ->
                    showEnvironmentWizard(project, status) { prepareRuntime { refreshNow() } }
                }
            })
            .also { it.notify(project) }
    }

    fun prepareRuntime(onReady: () -> Unit) {
        if (!project.isTrusted()) {
            Messages.showErrorDialog(project, "Настройка Graphify доступна в доверенном проекте.", "Graphify")
            return
        }
        val settings = project.service<GraphifySettings>()
        operationText.value = "Проверяю окружение Graphify…"
        scope.launch(Dispatchers.EDT) {
            try {
                settings.pythonPath = GraphifyRuntime.prepare(settings.pythonPath, requireOpenAi = true).toString()
                operationText.value = "Окружение Graphify готово."
                onReady()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val message = (error as? IllegalStateException)?.message
                    ?: "Не удалось подготовить окружение Graphify."
                operationText.value = message
                Messages.showErrorDialog(project, message, "Graphify")
            }
        }
    }

    fun configureIndex(directory: String, data: JsonObject, operation: String = "index-settings",
                       completed: (JsonObject) -> Unit) {
        val root = project.basePath?.let(Path::of)
        val relative = relativeIndexPath(directory)
        if (!project.isTrusted() || root == null || relative == null) {
            completed(JsonObject().apply { addProperty("state", "failed") })
            return
        }
        val config = project.service<GraphifySettings>().state
        scope.launch(Dispatchers.EDT) {
            val result = try {
                GraphifyRunner.execute(project, root, root.resolve(relative), config, operation, data)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                JsonObject().apply { addProperty("state", "failed") }
            }
            completed(result)
            if (operation != "skill-release") refreshNow()
        }
    }

    fun setupProject(directory: String, request: JsonObject, completed: (JsonObject) -> Unit) {
        if (operationJob?.isCompleted == false || operationRunning.value) return
        val root = project.basePath?.let(Path::of)
        val relative = relativeIndexPath(directory)
        if (!project.isTrusted() || root == null || relative == null) {
            Messages.showErrorDialog(project, "Настройка Graphify доступна в доверенном проекте.", "Graphify")
            return
        }
        val settings = project.service<GraphifySettings>()
        operationText.value = "Проверка окружения Python…"
        operationRunning.value = true
        val job = scope.launch(Dispatchers.EDT, start = CoroutineStart.LAZY) {
            val currentJob = kotlin.coroutines.coroutineContext[Job]
            fun showStage(message: String) {
                scope.launch(Dispatchers.EDT) {
                    if (operationJob == currentJob && operationRunning.value) operationText.value = message
                }
            }
            val result = try {
                operationText.value = "Проверка Git и первого коммита…"
                val entries = request.getAsJsonArray("include_roots")?.map { it.asString } ?: listOf(".")
                val gitIssue = GraphifyBootstrap.gitIssue(root, entries)
                check(gitIssue == null) { gitIssue.orEmpty() }
                operationText.value = "Поиск совместимого Python и Graphify…"
                settings.pythonPath = GraphifyRuntime.prepare(settings.pythonPath,
                    requireOpenAi = settings.providerUrl.isNotBlank(), onProgress = ::showStage).toString()
                operationText.value = "Сохранение области индексации…"
                GraphifyRunner.execute(project, root, root.resolve(relative), settings.state, "setup-project", request,
                    onProgress = { stage ->
                        val message = when (stage) {
                            "scope" -> "Сохранение области индексации…"
                            "index" -> "Построение локального индекса кода…"
                            "skill-check" -> "Проверка версии навыка на GitHub…"
                            "skill-download" -> "Загрузка файлов навыка с GitHub…"
                            "rules" -> "Установка навыка и запись инструкций…"
                            else -> null
                        }
                        if (message != null) showStage(message)
                    })
            } catch (error: CancellationException) {
                operationText.value = "Настройка отменена."
                throw error
            } catch (error: Exception) {
                JsonObject().apply {
                    addProperty("state", "failed")
                    val message = when {
                        error.message == "timeout" -> "Истекло время ожидания. ${operationText.value}"
                        error is IllegalStateException -> error.message
                        else -> null
                    }
                    addProperty("detail", message)
                }
            } finally {
                operationRunning.value = false
                refreshNow()
            }
            operationText.value = if (result["state"]?.asString == "ok") "Настройка завершена."
            else "Настройка Graphify требует внимания."
            operationJob = null
            completed(result)
        }
        operationJob = job
        job.start()
        ToolWindowManager.getInstance(project).getToolWindow("Graphify")?.activate(null)
    }

    private var skillCheckRunning = false

    fun checkSkillRelease(interactive: Boolean = true) {
        if (!project.isTrusted() || skillCheckRunning) return
        val settings = project.service<GraphifySettings>()
        val now = System.currentTimeMillis()
        if (!interactive && (!settings.skillUpdateChecks || now - settings.lastSkillCheck < 86_400_000L)) return
        skillCheckRunning = true
        val directory = settings.indexDirectory
        configureIndex(directory, JsonObject(), "skill-release") { result ->
            skillCheckRunning = false
            if (settings.indexDirectory != directory) return@configureIndex
            if (result["state"]?.asString != "ok") {
                if (interactive) Messages.showInfoMessage(project, skillReleaseError(result), "Graphify")
                return@configureIndex
            }
            settings.lastSkillCheck = now
            val release = result["release"].asString
            if (!result["available"].asBoolean) {
                if (interactive) Messages.showInfoMessage(project, "Навык Graphify актуален ($release).", "Graphify")
                return@configureIndex
            }
            val message = "Доступны материалы навыка Graphify $release."
            if (interactive) {
                if (Messages.showYesNoDialog(
                        project, "$message Загрузить из публичного репозитория Graphify?",
                        "Graphify", null
                    ) == Messages.YES) updateSkill(directory, release)
            } else {
                NotificationGroupManager.getInstance().getNotificationGroup("Graphify")
                    .createNotification("Обновление навыка Graphify", message, NotificationType.INFORMATION)
                    .addAction(NotificationAction.createSimpleExpiring("Обновить навык") {
                        updateSkill(directory, release)
                    }).notify(project)
            }
        }
    }

    private fun updateSkill(directory: String, release: String) {
        if (directory != project.service<GraphifySettings>().indexDirectory) {
            Messages.showInfoMessage(project, "Каталог индекса изменился. Проверьте обновления ещё раз.", "Graphify")
            return
        }
        val data = JsonObject().apply { addProperty("release", release) }
        configureIndex(directory, data, "skill-update") { result ->
            if (result["state"]?.asString == "ok") {
                Messages.showInfoMessage(project, "Материалы навыка обновлены до $release.", "Graphify")
            } else Messages.showErrorDialog(project, skillReleaseError(result), "Graphify")
        }
    }

    private fun skillReleaseError(result: JsonObject): String = when {
        result["state"]?.asString == "unconfigured" ->
            "Сначала подготовьте инструкции для агентов в настройках Graphify."
        result["error"]?.asString == "github-http" ->
            "GitHub вернул HTTP ${result["http_status"].asInt}."
        result["error"]?.asString == "github-network" ->
            "Не удалось подключиться к публичному репозиторию Graphify."
        else -> "Не удалось получить материалы навыка. Проверьте окружение и доступ к GitHub."
    }

    fun cancelOperation() { operationJob?.cancel() }

    fun run(operation: String, data: JsonObject? = null, showResult: Boolean = true,
            resultAction: ((JsonObject) -> Unit)? = null, automatic: AutoIndexAttempt? = null) {
        if (!project.isTrusted() || operationRunning.value || operationJob?.isCompleted == false) return
        val root = project.basePath?.let(Path::of) ?: return
        val settings = project.service<GraphifySettings>()
        val out = settings.indexPath(root) ?: return
        val config = settings.state
        val runnerData = if (automatic == null) data else JsonObject().apply {
            addProperty("automatic_id", automatic.id)
            addProperty("automatic_head", automatic.head)
        }
        if (automatic != null) automaticAttempt.value = automatic
        fun finishAutomatic(message: String, waitingToRetry: Boolean = false) {
            if (automatic != null) automaticAttempt.value = automatic.copy(result = message, waitingToRetry = waitingToRetry)
        }
        val updatingDocuments = operation == "update-docs"
        val labelingGroups = operation == "label-report"
        documentsRunning = updatingDocuments
        operationRunning.value = true
        operationText.value = when (operation) {
            "update-docs", "document-queue" -> "Документы: поиск файлов в области индексации…"
            "label-report" -> "Названия групп: подготовка графа…"
            else -> "Graphify выполняет операцию…"
        }
        operationJob = scope.launch(Dispatchers.EDT) {
            try {
                credentialJob?.join()
                val currentJob = kotlin.coroutines.coroutineContext[Job]
                var lastQueueRefresh = 0L
                val progressCallback: ((String) -> Unit)? = if (updatingDocuments || labelingGroups) { stage ->
                    scope.launch(Dispatchers.EDT) {
                        if (operationJob == currentJob && operationRunning.value) {
                            operationText.value = if (labelingGroups) labelProgress(stage) else documentProgress(stage)
                            val now = System.nanoTime()
                            if (lastQueueRefresh == 0L || now - lastQueueRefresh >= TimeUnit.SECONDS.toNanos(3)) {
                                lastQueueRefresh = now
                                refreshNow()
                            }
                        }
                    }
                } else null
                val result = GraphifyRunner.execute(project, root, out, config, operation, runnerData, onProgress = progressCallback)
                val state = result["state"].asString
                if (!showResult && operation == "update-code" && (state == "busy" || state == "dirty")) {
                    autoAttempt = null
                    autoRetryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                }
                val message = if (labelingGroups && state in setOf("updated", "partial")) {
                    val named = result["groups_named"]?.asInt ?: 0
                    val total = result["groups_total"]?.asInt ?: 0
                    val failed = result["label_batches_failed"]?.asInt ?: 0
                    "Отчёт обновлён. Новых названий: $named из $total." +
                        if (failed > 0) " Пакетов с ошибкой: $failed." else ""
                } else when (state) {
                    "updated" -> if (updatingDocuments) "Документов добавлено в индекс: ${result["indexed"]?.asInt ?: 0}."
                        else "Индекс обновлён."
                    "partial" -> listOfNotNull(
                        "Документы в очереди: ${result["documents"]?.asInt ?: 0}.",
                        result["indexed"]?.asInt?.takeIf { it > 0 }?.let { "Добавлено в индекс: $it." },
                        documentReason(result),
                    ).joinToString("\n")
                    "busy" -> "Индекс занят другой операцией Graphify."
                    "dirty" -> "Сохраните изменения в Git или дождитесь окончания операции Git."
                    "missing" -> "Индекс отсутствует. Выполните полный реиндекс."
                    "git-required" -> "Выберите папки одного Git-репозитория с первым коммитом."
                    "current" -> "Индекс актуален."
                    "selection-empty" -> "Выбранные документы уже обработаны или больше не входят в очередь."
                    "reindex" -> "Изменилась область индексации. Выполните полный реиндекс."
                    "code-first" -> "Сначала обновите индекс кода."
                    "removed" -> "Индекс перемещён в резервную копию."
                    "restored" -> "Индекс восстановлен."
                    "failed" -> when (val reason = result["error"]?.asString) {
                        "deep-outside-scope" -> "Выберите для Deep папки внутри области сканирования."
                        "report-provider" -> "В настройках Graphify укажите URL API, модель и ключ."
                        "report-labeling" -> "Провайдер не вернул названия групп. Отчёт сохранён без изменений."
                        "no-deep-roots" -> "Выберите области Deep в настройках Graphify."
                        "ast-failed-sources" -> astFailureMessage(result)
                        "svg-dependency" -> "Для экспорта SVG установите matplotlib в Python исполнителя."
                        else -> "Операция завершилась ошибкой. ${reason.orEmpty()}"
                    }
                    "ok" -> if (operation == "document-queue") "Очередь документов проверена."
                        else result["engine"]?.asString?.let { "Graphify $it доступен." } ?: "Операция выполнена."
                    else -> "Операция завершена."
                }
                if (state in setOf("updated", "partial") && operation in setOf("initialize", "rebuild")) {
                    settings.markIndexUsed()
                }
                finishAutomatic(
                    if (state == "partial") "Индекс кода обновлён. Документы ожидают обработки." else message,
                    waitingToRetry = state == "busy" || state == "dirty",
                )
                operationText.value = message
                operationRunning.value = false
                if (resultAction != null && state == "ok") {
                    operationJob = null
                    resultAction(result)
                }
                else if (showResult && result["error"]?.asString == "ast-failed-sources") {
                    if (offerAstExclusions(project, result)) {
                        operationJob = null
                        val exclusions = JsonObject().apply {
                            addProperty("save", true)
                            add("exclude_files", result.getAsJsonArray("failed_files"))
                        }
                        configureIndex(settings.indexDirectory, exclusions) { saved ->
                            if (saved["state"]?.asString == "ok") runIndexAction(IndexAction.REBUILD)
                            else Messages.showErrorDialog(project, "Не удалось сохранить исключения.", "Graphify")
                        }
                    }
                } else if (showResult && !updatingDocuments) Messages.showInfoMessage(project, message, "Graphify")
            } catch (error: CancellationException) {
                finishAutomatic("Обновление отменено.")
                operationText.value = "Операция отменена."
                throw error
            } catch (error: Exception) {
                if (error is GraphifyRuntimeMissing) {
                    val message = error.message.orEmpty()
                    finishAutomatic(message)
                    operationText.value = message
                } else {
                    finishAutomatic("Исполнитель недоступен. Проверьте путь к Python в настройках.")
                    operationText.value = "Исполнитель недоступен. Проверьте путь к Python в настройках."
                    if (showResult) Messages.showErrorDialog(project, operationText.value, "Graphify")
                }
            } finally {
                if (operationJob == kotlin.coroutines.coroutineContext[Job] || operationJob == null) {
                    documentsRunning = false
                    operationRunning.value = false
                }
                refreshNow()
            }
        }
    }

    fun start() {
        scope.launch(Dispatchers.EDT) { checkSkillRelease(interactive = false) }
        project.messageBus.connect().subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val root = project.basePath?.let(Path::of) ?: return
                val out = project.service<GraphifySettings>().indexPath(root)
                if (events.any { event ->
                        val path = runCatching { Path.of(event.path) }.getOrNull()
                        path != null && path.startsWith(root) && (out == null || !path.startsWith(out))
                    }) refreshNow()
            }
        })
        scope.launch {
            for (request in refreshRequests) {
                delay(450)
                refreshRequests.tryReceive()
                refresh()
            }
        }
        scope.launch {
            while (true) {
                refreshNow()
                delay(60_000)
            }
        }
    }

    fun autoUpdateChanged() {
        autoAttempt = null
        autoRetryAfter = null
        refreshNow()
    }

    fun refreshNow() {
        refreshRequests.trySend(Unit)
    }

    private suspend fun refresh() = refreshLock.withLock {
        val trusted = withContext(Dispatchers.EDT) { project.isTrusted() }
        val snapshot = if (trusted) withContext(Dispatchers.IO) { readSnapshot() }
        else GraphifySnapshot("Проверка доступна в доверенном проекте.")
        withContext(Dispatchers.EDT) {
            val settings = project.service<GraphifySettings>()
            mutableState.value = snapshot.copy(autoUpdateEnabled = settings.autoUpdate)
            if (snapshot.indexSeen) settings.markIndexUsed()
            if (!snapshot.indexMissing || !settings.onboardingEnabled || settings.state.indexUsedBefore) {
                setupHint?.expire()
                setupHint = null
            }
            if (snapshot.indexMissing && settings.onboardingEnabled && !settings.state.indexUsedBefore && !setupOffered) {
                setupOffered = true
                setupHint = NotificationGroupManager.getInstance().getNotificationGroup("Graphify Setup")
                    .createNotification("Graphify для этого проекта не настроен.", NotificationType.INFORMATION)
                    .addAction(NotificationAction.createSimpleExpiring("Настроить") { showGraphifySetup(project, this@GraphifyProject) })
                    .addAction(NotificationAction.createSimpleExpiring("Не показывать снова") {
                        settings.onboardingEnabled = false
                    })
                    .also { it.notify(project) }
            }
            val key = snapshot.notificationKey.takeIf { settings.notificationsEnabled }
            if (lastKey != key) {
                notification?.expire()
                notification = key?.let {
                    NotificationGroupManager.getInstance().getNotificationGroup("Graphify")
                        .createNotification("Граф требует обновления", snapshot.status, NotificationType.WARNING)
                        .addAction(NotificationAction.createSimple("Открыть Graphify") {
                            ToolWindowManager.getInstance(project).getToolWindow("Graphify")?.activate(null)
                        })
                        .also {
                            snapshot.action?.let { action ->
                                it.addAction(NotificationAction.createSimple(action.label) { runIndexAction(action) })
                            }
                            it.notify(project)
                        }
                }
                lastKey = key
            }
            if (!snapshot.canUpdateCode) {
                autoAttempt = null
                autoRetryAfter = null
            }
            if (settings.autoUpdate && snapshot.canUpdateCode && !operationRunning.value &&
                autoAttempt != snapshot.notificationKey && operationJob?.isCompleted != false &&
                autoRetryAfter?.let { System.nanoTime() - it < 0 } != true) {
                autoAttempt = snapshot.notificationKey
                autoRetryAfter = null
                run("update-code", showResult = false,
                    automatic = AutoIndexAttempt(java.util.UUID.randomUUID().toString(), snapshot.head))
            }
        }
    }

    private fun readSnapshot(): GraphifySnapshot {
        val root = project.basePath?.let { Path.of(it) }
            ?: return GraphifySnapshot("Каталог проекта отсутствует.")
        val out = project.service<GraphifySettings>().indexPath(root)
            ?: return GraphifySnapshot("Укажите каталог индекса в настройках Graphify.")
        if (!Files.exists(out)) return GraphifySnapshot("Индекс Graphify отсутствует.", indexMissing = true, action = IndexAction.SETUP)
        if (!Files.isDirectory(out)) return GraphifySnapshot("Путь индекса занят файлом.")
        if (!isInsideProject(root, out)) return GraphifySnapshot("Каталог индекса находится вне проекта.")
        val graphExists = Files.isRegularFile(out.resolve("graph.json"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        if (!Files.exists(out.resolve("graph.json"))) {
            val history = runCatching {
                Files.newDirectoryStream(out, ".graphify-backup-*").use { entries ->
                    entries.any { Files.isRegularFile(it.resolve("graph.json"), java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                }
            }.getOrDefault(false)
            return GraphifySnapshot("Индекс Graphify отсутствует.", indexMissing = !history, indexSeen = history, action = IndexAction.SETUP)
        }
        val report = readArtifact(out, "GRAPH_REPORT.md", tail = false)
        val ideLog = readArtifact(out, "ide-update.log", tail = true)
        val legacyLog = readArtifact(out, "update.log", tail = true)
        val log = listOf("update.log" to legacyLog, "ide-update.log" to ideLog).mapNotNull { (name, text) ->
            text.takeIf(String::isNotEmpty)?.let { "$name\n$it" }
        }.joinToString("\n\n")
        val loggedAttempt = readAutomaticAttempt(ideLog)
        return try {
            val script = javaClass.getResourceAsStream("/engine/status.py")
                ?.use { it.readBytes() } ?: error("missing engine")
            val configuredPython = Path.of(project.service<GraphifySettings>().pythonPath)
            val python = if (configuredPython.isAbsolute && Files.isExecutable(configuredPython))
                configuredPython.toString() else "/usr/bin/python3"
            val process = ProcessBuilder(python, "-E", "-", "check",
                "--root", root.toString(), "--out", out.toString())
                .directory(root.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            try {
                process.outputStream.use { it.write(script) }
                if (!process.waitFor(20, TimeUnit.SECONDS)) error("status timeout")
                val result = process.inputStream.bufferedReader().use {
                    JsonParser.parseReader(it).asJsonObject
                }
                check(result["protocol"]?.asInt == 1)
                val state = result["state"].asString
                val summary = when (state) {
                    "current" -> "Индекс актуален."
                    "dirty" -> "В области индексации есть незакоммиченные изменения."
                    "stale" -> "Индекс требует обновления."
                    "reindex" -> when (result["reason"]?.asString) {
                        "scope-changed" -> "Область индексации изменилась. Переиндексируйте граф."
                        "missing-commit" -> "Коммит индекса отсутствует в истории Git. Переиндексируйте граф."
                        else -> "Нужен полный реиндекс."
                    }
                    "missing" -> "Индекс Graphify отсутствует."
                    "git-required" -> "Выберите папки одного Git-репозитория с первым коммитом."
                    else -> when (result["error"]?.asString) {
                        "ValueError", "JSONDecodeError", "TypeError", "KeyError" -> "Проверьте конфигурацию области и формат графа."
                        "CalledProcessError" -> "Git не смог проверить состояние индекса."
                        "TimeoutExpired" -> "Git не ответил вовремя."
                        else -> "Проверка индекса завершилась ошибкой."
                    }
                }
                val commit = result["indexed_commit"]?.asString
                val pending = result["documents_pending"]?.asBoolean == true
                val details = listOfNotNull(
                    summary,
                    commit?.let { "Индекс: ${it.take(9)} · узлов: ${result["nodes"].asInt} · связей: ${result["links"].asInt}" },
                    "Документация ожидает обновления. Подробности во вкладке «Очередь».".takeIf { pending },
                ).joinToString("\n")
                val key = "$state:${result["head"]}:$commit:$pending".takeIf { state == "stale" || state == "reindex" }
                val canUpdate = state == "stale" && result["scoped_commit_changes"]?.asBoolean == true
                val action = when {
                    state == "reindex" -> IndexAction.REBUILD
                    canUpdate || state == "current" -> IndexAction.UPDATE
                    state == "stale" && pending -> IndexAction.DOCS
                    else -> null
                }
                GraphifySnapshot(details, report, log, key, canUpdate, indexSeen = graphExists, action = action,
                    gitState = state, head = result["head"]?.asString, loggedAutomaticAttempt = loggedAttempt,
                    documentQueue = runCatching { readDocumentQueue(out, pending, state) }
                        .getOrDefault(DocumentQueueView("Не удалось прочитать очередь. Нажмите «Проверить очередь».")))
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            GraphifySnapshot("Проверка индекса завершилась ошибкой.", report, log, indexSeen = graphExists,
                loggedAutomaticAttempt = loggedAttempt)
        }
    }

    private fun labelProgress(stage: String): String = when (stage) {
        "label-prepare" -> "Названия групп: подготовка графа…"
        "label-publish" -> "Названия получены. Записываю отчёт и граф…"
        else -> runCatching {
            val progress = JsonParser.parseString(stage.removePrefix("label-progress:")).asJsonObject
            val done = progress["done"].asInt
            val total = progress["total"].asInt
            val named = progress["groups_named"].asInt
            val groups = progress["groups_total"].asInt
            val failed = progress["label_batches_failed"].asInt
            val examples = progress.getAsJsonArray("examples").joinToString(" · ") { it.asString }
            val failures = if (failed > 0) " · с ошибкой: $failed" else ""
            val summary = "Названия получены для $named из $groups групп. Пакетов завершено: $done из $total$failures."
            if (examples.isBlank()) summary else "$summary\nПоследние названия: $examples"
        }.getOrDefault("Названия групп: ожидаю ответ API…")
    }

    private fun documentProgress(stage: String): String = when (stage) {
        "documents-provider" -> "Документы: обработка на настроенном провайдере…"
        "documents-publish" -> "Документы: проверка результата и запись в граф…"
        else -> {
            val counts = stage.removePrefix("documents-progress:").split(':').mapNotNull(String::toIntOrNull)
            if (counts.size >= 2) {
                val failed = counts.getOrNull(2)?.let { " · с ошибкой: $it" }.orEmpty()
                "Документы: сохранено файлов ${counts[0]} из ${counts[1]}$failed"
            } else "Документы: обработка…"
        }
    }

    private fun documentReason(result: JsonObject): String? = when (result["reason"]?.asString) {
        "provider-not-configured" -> {
            val fields = result.getAsJsonArray("missing_provider_fields")?.mapNotNull {
                when (it.asString) {
                    "url" -> "адрес API"
                    "model" -> "модель"
                    "key" -> "ключ для этого адреса"
                    else -> null
                }
            }.orEmpty()
            if (fields.isEmpty()) "Запросы не отправлялись. Проверьте профиль провайдера в настройках Graphify."
            else "Запросы не отправлялись. Проверьте следующие поля: ${fields.joinToString()}."
        }
        "openai-sdk-missing" -> "Запросы не отправлялись. Выбранный Python не может загрузить OpenAI SDK. Нажмите «Подготовить окружение» в настройках Graphify."
        "provider-timeout" -> "Провайдер не ответил вовремя."
        "provider-error" -> result["http_status"]?.asInt?.let { "Провайдер вернул HTTP $it." }
            ?: "Не удалось выполнить запрос к провайдеру."
        "incomplete" -> "Файлы без полного результата остались в очереди."
        "graph-validation" -> "Результат отклонён проверкой целостности графа."
        "local-error" -> "Ошибка при подготовке или записи индекса."
        else -> null
    }

    private fun readDocumentQueue(out: Path, pending: Boolean, indexState: String): DocumentQueueView {
        fun read(name: String): JsonObject? = runCatching {
            val file = out.resolve(name)
            if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 8_000_000) return@runCatching null
            Files.newBufferedReader(file).use { JsonParser.parseReader(it).asJsonObject }
        }.getOrNull()
        val queue = read("documents-queue.json")
        val attempt = read("documents-attempt.json")
        val files = queue?.getAsJsonArray("files")
        val count = queue?.get("count")?.asInt
        val timeout = attempt?.get("request_timeout_seconds")?.asDouble
        val timings = attempt?.getAsJsonObject("file_timings")
        fun elapsed(timing: JsonObject): String {
            val millis = timing["elapsed_ms"].asLong
            return if (millis < 1000) "<1 с" else "${millis / 1000} с"
        }
        val failedFiles = attempt?.getAsJsonArray("failed_files")?.associate { entry ->
            val failure = entry.asJsonObject
            val reasons = failure.getAsJsonArray("reasons").joinToString(", ") { reason ->
                when (val code = reason.asString) {
                    "timeout", "provider-timeout" -> failure["request_timeout_seconds"]?.asInt?.let {
                        "тайм-аут запроса (лимит $it с)"
                    } ?: "тайм-аут запроса"
                    "other", "provider-error" -> "ошибка провайдера"
                    "response-empty" -> "модель вернула пустой ответ"
                    "response-no-graph" -> "в ответе модели нет разбираемых узлов и связей"
                    "response-truncated" -> "ответ модели обрезан лимитом токенов"
                    "source-mismatch" -> "модель указала другой или неверный путь к исходнику"
                    "nodes-without-source" -> "модель вернула узлы без подтверждаемой привязки к файлу"
                    "edges-without-nodes" -> "модель вернула связи без узлов"
                    "unattributed-slices" -> "часть документа осталась без привязанных узлов"
                    "source-omitted" -> "модель вернула результат без узлов для этого файла"
                    "incomplete" -> "неполный результат"
                    "file-changed" -> "файл изменился во время обработки"
                    "local-io" -> "ошибка чтения файла или записи результата"
                    else -> code
                }
            }
            val stats = failure.getAsJsonObject("response")?.let {
                val counts = "узлов: ${it["nodes"].asInt}, связей: ${it["edges"].asInt}, узлов без пути: ${it["without_source"].asInt}"
                val chunks = it["incomplete_chunks"]?.asInt
                if (chunks == null) counts else "$counts, неполных частей: $chunks"
            }
            val path = failure["path"].asString
            val duration = timings?.getAsJsonObject(path)?.let { "обработка файла: ${elapsed(it)}" }
            path to listOfNotNull(reasons, stats, duration).joinToString(" · ")
        }.orEmpty()
        val rows = files?.map { file ->
            val row = file.asJsonObject
            val path = row["path"].asString
            val reason = failedFiles[path]
            QueuedDocument(path, row["size_bytes"]?.takeUnless { it.isJsonNull }?.asLong,
                if (reason != null) "Ошибка" else if (row["changed"].asBoolean) "Изменён" else "Новый", reason)
        }.orEmpty()
        val summary = buildString {
            if (indexState in setOf("dirty", "reindex", "stale") && !pending)
                appendLine("Обновите индекс кода или пересчитайте очередь, чтобы учесть последние изменения.")
            when {
                count == null && pending -> appendLine("Список ещё не сохранён. Нажмите «Проверить очередь».")
                count == null || count == 0 -> appendLine("Документов к обработке нет.")
                else -> appendLine("Документов в очереди: $count.")
            }
            if (count != null && count > rows.size) appendLine("Показано первых файлов: ${rows.size}.")
            if (attempt == null) {
                appendLine("Подробности предыдущих запусков отсутствуют.")
            } else {
                val finished = attempt["finished"]?.asString
                val time = finished ?: attempt["started"]?.asString.orEmpty()
                val localTime = runCatching {
                    java.time.OffsetDateTime.parse(time).atZoneSameInstant(java.time.ZoneId.systemDefault())
                        .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss z"))
                }.getOrDefault(time)
                appendLine("Последний запуск: $localTime")
                attempt["destination"]?.asString?.let { appendLine("Провайдер: $it") }
                attempt["model"]?.asString?.let { appendLine("Модель: $it") }
                timeout?.let { appendLine("Тайм-аут одного запроса: ${it.toInt()} с.") }
                attempt["workers"]?.asInt?.let { appendLine("Параллельных обработчиков: $it.") }
                val processing = attempt.has("destination")
                attempt["queued"]?.asInt?.let {
                    appendLine(if (processing) "Передано семантическому исполнителю: $it. Повторно используемые результаты берутся из кеша."
                        else "Найдено для обработки: $it.")
                }
                attempt["processed"]?.asInt?.let { appendLine("Сохранено полных результатов по файлам: $it.") }
                attempt["reused"]?.asInt?.takeIf { it > 0 }?.let { appendLine("Восстановлено из предыдущей попытки: $it.") }
                attempt["retried"]?.asInt?.takeIf { it > 0 }?.let { appendLine("Повторно запрошено после неполного ответа модели: $it.") }
                val outcome = when (attempt["state"]?.asString) {
                    "scanning", "processing" -> "Итог запуска ещё не записан."
                    "updated" -> "В индекс добавлено: ${attempt["indexed"]?.asInt ?: 0}. Удалено из индекса: ${attempt["removed"]?.asInt ?: 0}."
                    "current" -> "Обновление документации не требуется."
                    "partial" -> "В индекс добавлено: ${attempt["indexed"]?.asInt ?: 0}. Остальные файлы ожидают обработки."
                    "dirty" -> "В области индексации есть незакоммиченные изменения."
                    "code-first", "reindex" -> "Сначала обновите индекс кода."
                    "cancelled" -> "Операция отменена."
                    else -> "Обновление не завершено."
                }
                appendLine(outcome)
                documentReason(attempt)?.let { appendLine(it) }
                attempt["failed_chunks"]?.asInt?.takeIf { it > 0 }?.let { appendLine("Пакетов с ошибкой: $it.") }
                for ((category, total) in attempt.getAsJsonObject("failures")?.entrySet().orEmpty()) {
                    val label = when (category) {
                        "timeout", "provider-timeout" -> "Тайм-аут"
                        "source-mismatch" -> "Неверная привязка ответа к исходнику"
                        "nodes-without-source" -> "Узлы без привязки к исходнику"
                        "edges-without-nodes" -> "Связи без узлов"
                        "unattributed-slices" -> "Части документа без привязанных узлов"
                        "response-empty" -> "Пустой ответ модели"
                        "response-no-graph" -> "Ответ без разбираемых узлов и связей"
                        "response-truncated" -> "Ответ обрезан лимитом токенов"
                        "other" -> "Другая ошибка провайдера"
                        else -> category
                    }
                    appendLine("  $label: ${total.asInt}")
                }
                val timedFiles = timings?.entrySet().orEmpty()
                if (timedFiles.isNotEmpty()) {
                    appendLine()
                    appendLine("Длительность обработки файлов в этом запуске:")
                    for ((path, data) in timedFiles.sortedByDescending { it.value.asJsonObject["elapsed_ms"].asLong }.take(20)) {
                        val timing = data.asJsonObject
                        val state = if (timing["state"].asString == "completed") "результат сохранён" else "ошибка"
                        appendLine("  ${elapsed(timing)} · $state · $path")
                    }
                    if (timedFiles.size > 20) appendLine("Показано 20 самых долгих из ${timedFiles.size}.")
                }
            }
        }.trimEnd()
        return DocumentQueueView(summary, rows)
    }

    private fun readAutomaticAttempt(log: String): AutoIndexAttempt? =
        log.lineSequence().filter { it.contains("\"automatic_id\"") }.lastOrNull()?.let { line ->
            runCatching {
                val entry = JsonParser.parseString(line).asJsonObject
                val state = entry["state"].asString
                val outcome = when (state) {
                    "updated" -> "Индекс обновлён."
                    "partial" -> "Индекс кода обновлён. Документы ожидают обработки."
                    "dirty" -> "В области индексации есть незакоммиченные изменения."
                    "busy" -> "Индекс был занят другой операцией."
                    "current" -> "Индекс актуален."
                    "cancelled" -> "Обновление отменено."
                    "reindex" -> "Требуется полный реиндекс."
                    else -> "Автообновление не завершено."
                }
                AutoIndexAttempt(entry["automatic_id"].asString, entry["commit"]?.asString,
                    java.time.Instant.parse(entry["time"].asString), outcome, state == "busy" || state == "dirty")
            }.getOrNull()
        }

    private fun readArtifact(out: Path, name: String, tail: Boolean): String =
        runCatching {
            val file = out.resolve(name)
            if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return ""
            java.io.RandomAccessFile(file.toFile(), "r").use {
                val size = minOf(it.length(), 256_000).toInt()
                if (tail) it.seek(it.length() - size)
                ByteArray(size).also(it::readFully).toString(Charsets.UTF_8)
            }
        }.getOrDefault("")

    private fun isInsideProject(root: Path, file: Path): Boolean =
        runCatching { file.toRealPath().startsWith(root.toRealPath()) }.getOrDefault(false)

    fun openSource(node: JsonObject) {
        if (!project.isTrusted()) return
        val root = project.basePath?.let(Path::of) ?: return
        val source = node["source_file"]?.takeUnless { it.isJsonNull }?.asString ?: return
        scope.launch(Dispatchers.EDT) {
            val path = withContext(Dispatchers.IO) {
                runCatching { root.resolve(source).toRealPath() }.getOrNull()
                    ?.takeIf { Files.isRegularFile(it) && isInsideProject(root, it) }
            }
            val file = path?.let { LocalFileSystem.getInstance().findFileByNioFile(it) }
            if (file == null) {
                Messages.showInfoMessage(project, "Исходник в проекте не найден.", "Graphify")
                return@launch
            }
            val location = node["source_location"]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
            val line = Regex("[0-9]+").find(location)?.value?.toIntOrNull() ?: 1
            OpenFileDescriptor(project, file, (line - 1).coerceAtLeast(0), 0).navigate(true)
        }
    }

    fun withGraphFile(open: (Path) -> Unit) {
        if (!project.isTrusted()) return
        val base = project.basePath ?: return
        val root = Path.of(base)
        val file = project.service<GraphifySettings>().indexPath(root)?.resolve("graph.html") ?: return
        scope.launch {
            val available = withContext(Dispatchers.IO) { Files.isRegularFile(file) && isInsideProject(root, file) }
            withContext(Dispatchers.EDT) {
                if (available) open(file)
                else Messages.showInfoMessage(project, "HTML-граф не найден. Сначала создайте или обновите индекс.", "Graphify")
            }
        }
    }
}

internal fun isGraphifyProject(project: Project): Boolean =
    !project.isDefault && !project.isDisposed && project.basePath != null &&
        !LightEdit.owns(project) && !WelcomeScreenProjectProvider.isWelcomeScreenProject(project)

internal class GraphifyStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (isGraphifyProject(project)) project.service<GraphifyProject>().start()
    }
}
