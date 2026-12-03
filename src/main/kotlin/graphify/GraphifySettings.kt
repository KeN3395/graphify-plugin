package graphify

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ConfigurableProvider
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.Messages
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.InlineBanner
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import java.awt.Font
import java.net.URI
import javax.swing.event.DocumentEvent
import java.nio.file.InvalidPathException
import java.nio.file.Path

@Service(Service.Level.PROJECT)
@State(name = "GraphifySettings", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class GraphifySettings :
    SerializablePersistentStateComponent<GraphifySettings.Values>(Values()) {

    data class Values(
        @JvmField var indexDirectory: String = ".agents/graphify",
        @JvmField var notificationsEnabled: Boolean = true,
        @JvmField var pythonPath: String = Path.of(System.getProperty("user.home"), ".local/share/graphify/bin/python").toString(),
        @JvmField var providerUrl: String = "",
        @JvmField var providerModel: String = "",
        @JvmField var providerTimeout: String = "60",
        @JvmField var providerConcurrency: String = "1",
        @JvmField var autoUpdate: Boolean = false,
        @JvmField var backupRetention: String = "5",
        @JvmField var onboardingEnabled: Boolean = true,
        @JvmField var indexUsedBefore: Boolean = false,
        @JvmField var syncAgentRules: Boolean = false,
        @JvmField var skillUpdateChecks: Boolean = true,
        @JvmField var lastSkillCheck: Long = 0,
    )

    var indexDirectory: String
        get() = state.indexDirectory
        set(value) { updateState { it.copy(indexDirectory = value.trim()) } }

    var notificationsEnabled: Boolean
        get() = state.notificationsEnabled
        set(value) { updateState { it.copy(notificationsEnabled = value) } }

    var pythonPath: String
        get() = state.pythonPath
        set(value) { updateState { it.copy(pythonPath = value.trim()) } }

    var providerUrl: String
        get() = state.providerUrl
        set(value) { updateState { it.copy(providerUrl = value.trim()) } }

    var providerModel: String
        get() = state.providerModel
        set(value) { updateState { it.copy(providerModel = value.trim()) } }

    var providerTimeout: String
        get() = state.providerTimeout
        set(value) { updateState { it.copy(providerTimeout = value.trim()) } }

    var providerConcurrency: String
        get() = state.providerConcurrency
        set(value) { updateState { it.copy(providerConcurrency = value.trim()) } }

    var autoUpdate: Boolean
        get() = state.autoUpdate
        set(value) { updateState { it.copy(autoUpdate = value) } }

    var backupRetention: String
        get() = state.backupRetention
        set(value) { updateState { it.copy(backupRetention = value.trim()) } }

    var onboardingEnabled: Boolean
        get() = state.onboardingEnabled
        set(value) { updateState { it.copy(onboardingEnabled = value) } }

    var syncAgentRules: Boolean
        get() = state.syncAgentRules
        set(value) { updateState { it.copy(syncAgentRules = value) } }

    var skillUpdateChecks: Boolean
        get() = state.skillUpdateChecks
        set(value) { updateState { it.copy(skillUpdateChecks = value) } }

    var lastSkillCheck: Long
        get() = state.lastSkillCheck
        set(value) { updateState { it.copy(lastSkillCheck = value) } }

    fun markIndexUsed() {
        if (!state.indexUsedBefore) updateState { it.copy(indexUsedBefore = true) }
    }

    fun indexPath(root: Path): Path? =
        relativeIndexPath(indexDirectory)?.let(root::resolve)
}

internal fun relativeIndexPath(input: String): Path? {
    val path = try {
        Path.of(input.trim()).normalize()
    } catch (_: InvalidPathException) {
        return null
    }
    return path.takeUnless { it.isAbsolute || it.toString().isEmpty() || it.startsWith("..") || it.any { part -> part.toString().equals(".git", ignoreCase = true) } }
}

internal class GraphifyConfigurableProvider(private val project: Project) : ConfigurableProvider() {
    override fun canCreateConfigurable() = isGraphifyProject(project)

    override fun createConfigurable() = GraphifyConfigurable(project)
}

internal class GraphifyConfigurable(private val project: Project) : BoundConfigurable("Graphify") {
    override fun createPanel(): DialogPanel {
        val settings = project.service<GraphifySettings>()
        val graphify = project.service<GraphifyProject>()
        val indexFields = GraphifyIndexFields(project, graphify, settings.indexDirectory)
        val pythonField = com.intellij.ui.components.JBTextField(32)
        var token: javax.swing.JPasswordField? = null
        val urlField = com.intellij.ui.components.JBTextField(28)
        val modelField = com.intellij.openapi.ui.ComboBox<String>().apply { isEditable = true }
        val keyStatus = com.intellij.ui.components.JBLabel()
        val feedbackPanel = InlineBanner("").apply { isVisible = false }
        fun showFeedback(message: String, error: Boolean = false) {
            feedbackPanel.status = if (error) EditorNotificationPanel.Status.Error else EditorNotificationPanel.Status.Info
            feedbackPanel.setMessage(message)
            feedbackPanel.isVisible = true
        }
        fun refreshKeyStatus() {
            val url = urlField.text.trim()
            if (url.isBlank()) {
                keyStatus.text = "Укажите адрес API"
                return
            }
            keyStatus.text = "Проверяю хранилище…"
            graphify.checkSavedToken(url) { saved ->
                if (url != urlField.text.trim()) return@checkSavedToken
                keyStatus.text = when (saved) {
                    true -> "Ключ сохранён в PasswordSafe"
                    false -> "Для этого адреса ключ не сохранён"
                    null -> "Хранилище ключей недоступно"
                }
                keyStatus.font = keyStatus.font.deriveFont(if (saved == true) Font.BOLD else Font.PLAIN)
            }
        }
        val keyTimer = javax.swing.Timer(350) { refreshKeyStatus() }.apply { isRepeats = false }
        urlField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                val selected = modelField.editor.item
                modelField.model = javax.swing.DefaultComboBoxModel()
                modelField.editor.item = selected
                feedbackPanel.isVisible = false
                keyTimer.restart()
            }
        })
        var checking = false
        fun selectedModel() = modelField.editor.item?.toString()?.trim().orEmpty()
        fun checkProvider(loadModels: Boolean) {
            if (checking) return
            val url = urlField.text.trim()
            val key = token?.password?.let { value ->
                (if (value.isNotEmpty()) String(value) else null).also { value.fill('\u0000') }
            }
            checking = true
            showFeedback(if (loadModels) "Загружаю список моделей…" else "Проверяю модель…")
            val config = settings.state.copy(providerUrl = url, providerModel = selectedModel())
            graphify.checkProvider(config, key, if (loadModels) "provider-models" else "test-provider") { result ->
                checking = false
                if (url != urlField.text.trim()) {
                    showFeedback("Адрес API изменился. Загрузите модели для нового адреса.")
                } else if (result["state"]?.asString != "ok") {
                    showFeedback(providerError(result), error = true)
                } else if (loadModels) {
                    val models = result["models"].asJsonArray.map { it.asString }
                    val previous = selectedModel()
                    modelField.model = javax.swing.DefaultComboBoxModel(models.toTypedArray())
                    modelField.selectedItem = previous.takeIf { it in models }
                    modelField.editor.item = previous.takeIf { it in models }.orEmpty()
                    showFeedback("Доступно моделей: ${models.size}. Выберите модель в списке выше.")
                } else {
                    showFeedback("Проверка прошла. Модель ответила на тестовый запрос.")
                }
            }
        }
        return panel {
            group("Индекс проекта и правила для агентов") {
                indexFields.rows(this)
                row {
                    checkBox("Проверять обновления навыка на GitHub").bindSelected(settings::skillUpdateChecks)
                        .comment("Проверка касается инструкций для агентов. Версия движка и плагина обновляются отдельно.")
                }
                row { button("Проверить обновления навыка") { graphify.checkSkillRelease() } }
            }
            row {
                checkBox("Уведомлять, когда граф требует обновления")
                    .bindSelected(settings::notificationsEnabled)
                    .comment("Сообщает об изменениях в индексируемой области.")
            }
            row {
                checkBox("Предлагать настройку Graphify при открытии проекта")
                    .bindSelected(settings::onboardingEnabled)
                    .comment("Показывает приглашение к мастеру в проекте без настроенного индекса.")
            }
            row {
                checkBox("Автоматически обновлять индекс кода")
                    .bindSelected(settings::autoUpdate)
                    .comment("Обновление запускается при чистом рабочем дереве в области индексации.")
            }
            row("Хранить версий индекса:") {
                textField().bindText(settings::backupRetention)
                    .comment("От 1 до 100. Лимит применяется при создании следующей копии.")
                    .validationOnApply {
                        if (it.text.trim().toIntOrNull() in 1..100) null else error("Введите число от 1 до 100.")
                    }
            }
            group("Локальный исполнитель") {
                row("Python с Graphify:") {
                    cell(pythonField).bindText(settings::pythonPath)
                        .comment("Абсолютный путь к Python с graphifyy 0.9.96.")
                        .validationOnApply {
                            if (runCatching { Path.of(it.text.trim()).isAbsolute }.getOrDefault(false)) null
                            else error("Укажите абсолютный путь к Python.")
                        }
                }
                row {
                    button("Мастер окружения") {
                        graphify.inspectRuntime { status ->
                            showEnvironmentWizard(project, status) {
                                graphify.prepareRuntime {
                                    pythonField.text = settings.pythonPath
                                    Messages.showInfoMessage(project, "Окружение Graphify готово.", "Graphify")
                                }
                            }
                        }
                    }.comment("Проверяет Git, Python и пакеты. При необходимости устанавливает Python и Graphify.")
                }
            }
            group("Модель для индексации документации") {
                row {
                    comment("Действие «Обновить документацию» отправляет текст изменённых документов " +
                        "на указанный сервер, чтобы извлечь понятия и связи для графа. Индекс кода строится локально.")
                }

                row("URL API:") {
                    cell(urlField).align(AlignX.FILL).resizableColumn().bindText(settings::providerUrl)
                        .comment("OpenAI-совместимый HTTPS URL. Пустое поле оставляет режим «Только код».")
                        .validationOnApply {
                            val text = it.text.trim()
                            val uri = runCatching { URI(text) }.getOrNull()
                            if (text.isEmpty() || uri?.scheme == "https" && uri.host != null &&
                                uri.userInfo == null && uri.query == null && uri.fragment == null) null
                            else error("Укажите HTTPS URL API без учётных данных или параметров.")
                        }
                }
                row("Ключ API:") {
                    passwordField().also { token = it.component }.align(AlignX.FILL).resizableColumn()
                        .comment("Введите ключ для подключения или замены. Сохранённый ключ остаётся в хранилище PhpStorm.")
                }
                row("Хранилище:") { cell(keyStatus).align(AlignX.FILL).resizableColumn() }
                row("Модель:") {
                    cell(modelField).align(AlignX.FILL).resizableColumn()
                        .comment("Используется для анализа документов, Deep и именования групп. «Загрузить модели» запрашивает список у API.")
                }
                row("Тайм-аут запроса, с:") {
                    textField().align(AlignX.FILL).resizableColumn().bindText(settings::providerTimeout)
                        .comment("Предел ожидания одного ответа. Очередь продолжит обработку других файлов после ошибки.")
                        .validationOnApply {
                        if (it.text.trim().toIntOrNull() in 1..600) null else error("От 1 до 600 секунд.")
                    }
                }
                row("Параллельные запросы:") {
                    textField().align(AlignX.FILL).resizableColumn().bindText(settings::providerConcurrency)
                        .comment("Сколько запросов может выполняться одновременно. Уменьшите при ограничениях провайдера.")
                        .validationOnApply {
                        if (it.text.trim().toIntOrNull() in 1..8) null else error("От 1 до 8 запросов.")
                    }
                }
                row {
                    button("Загрузить модели") { checkProvider(loadModels = true) }
                    button("Проверить модель") { checkProvider(loadModels = false) }
                    button("Удалить сохранённый ключ") {
                        val endpoint = urlField.text.trim()
                        if (endpoint.isNotBlank() && Messages.showYesNoDialog(
                                project, "Удалить ключ для указанного адреса API?", "Graphify", null
                            ) == Messages.YES) {
                            graphify.storeToken(endpoint, null) { removed ->
                                showFeedback(if (removed) "Сохранённый ключ удалён." else "Не удалось удалить ключ.", !removed)
                                refreshKeyStatus()
                            }
                        }
                    }
                }
                row { cell(feedbackPanel).align(AlignX.FILL).resizableColumn() }
            }
            onIsModified {
                indexFields.scopesEdited() || settings.indexDirectory != indexFields.directory.text.trim() ||
                    settings.syncAgentRules != indexFields.writeAutomatically.isSelected
            }
            onIsModified { selectedModel() != settings.providerModel }
            onIsModified { token?.password?.let { value ->
                value.isNotEmpty().also { value.fill('\u0000') }
            } ?: false }
            onReset {
                indexFields.directory.text = settings.indexDirectory
                indexFields.writeAutomatically.isSelected = settings.syncAgentRules
                indexFields.reset()
                token?.text = ""
                modelField.model = javax.swing.DefaultComboBoxModel()
                modelField.editor.item = settings.providerModel
                feedbackPanel.isVisible = false
                refreshKeyStatus()
            }
            onApply {
                val directory = indexFields.directory.text.trim()
                if (relativeIndexPath(directory) == null) {
                    throw com.intellij.openapi.options.ConfigurationException("Укажите каталог индекса внутри проекта.")
                }
                val indexChanged = directory != settings.indexDirectory || indexFields.scopesEdited() ||
                    settings.syncAgentRules != indexFields.writeAutomatically.isSelected
                if (indexChanged) {
                    val sync = indexFields.writeAutomatically.isSelected
                    indexFields.apply {
                        settings.indexDirectory = directory
                        settings.syncAgentRules = sync
                    }
                }
                settings.providerModel = selectedModel()
                token?.password?.let {
                    if (it.isNotEmpty()) graphify.storeToken(urlField.text.trim(), String(it)) { stored ->
                        showFeedback(if (stored) "Ключ сохранён в PasswordSafe." else "Не удалось сохранить ключ.", !stored)
                        refreshKeyStatus()
                    }
                    it.fill('\u0000')
                }
                token?.text = ""
                graphify.refreshNow()
            }
        }
    }
}
