package graphify

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import java.net.URI
import java.nio.file.InvalidPathException
import java.nio.file.Path

@Service(Service.Level.PROJECT)
@State(name = "GraphifySettings", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class GraphifySettings :
    SerializablePersistentStateComponent<GraphifySettings.Values>(Values()) {

    data class Values(
        val indexDirectory: String = ".agents/graphify",
        val notificationsEnabled: Boolean = true,
        val pythonPath: String = Path.of(System.getProperty("user.home"), ".local/share/graphify/bin/python").toString(),
        val providerUrl: String = "",
        val providerModel: String = "",
        val providerTimeout: String = "60",
        val providerConcurrency: String = "1",
        val autoUpdate: Boolean = false,
        val backupRetention: String = "5",
        val onboardingEnabled: Boolean = true,
        val indexUsedBefore: Boolean = false,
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

internal class GraphifyConfigurable(private val project: Project) : BoundConfigurable("Graphify") {
    override fun createPanel(): DialogPanel {
        val settings = project.service<GraphifySettings>()
        val graphify = project.service<GraphifyProject>()
        var token: javax.swing.JPasswordField? = null
        val urlField = com.intellij.ui.components.JBTextField(28)
        val modelField = com.intellij.openapi.ui.ComboBox<String>().apply { isEditable = true }
        val feedback = com.intellij.ui.components.JBLabel()
        var checking = false
        fun selectedModel() = modelField.editor.item?.toString()?.trim().orEmpty()
        fun checkProvider(loadModels: Boolean) {
            if (checking) return
            val url = urlField.text.trim()
            val key = token?.password?.let { value ->
                (if (value.isNotEmpty()) String(value) else null).also { value.fill('\u0000') }
            }
            checking = true
            feedback.text = if (loadModels) "Загружаю модели…" else "Проверяю модель…"
            val config = settings.state.copy(providerUrl = url, providerModel = selectedModel())
            graphify.checkProvider(config, key, if (loadModels) "provider-models" else "test-provider") { result ->
                checking = false
                if (url != urlField.text.trim()) {
                    feedback.text = "URL изменился. Загрузите модели для нового адреса."
                } else if (result["state"]?.asString != "ok") {
                    feedback.text = providerError(result)
                } else if (loadModels) {
                    val models = result["models"].asJsonArray.map { it.asString }
                    val previous = selectedModel()
                    modelField.model = javax.swing.DefaultComboBoxModel(models.toTypedArray())
                    modelField.selectedItem = previous.takeIf { it in models }
                    modelField.editor.item = previous.takeIf { it in models }.orEmpty()
                    feedback.text = "Доступно моделей: ${models.size}. Выберите модель."
                } else {
                    feedback.text = "Модель ответила на тестовый запрос."
                }
            }
        }
        return panel {
            group("Индекс проекта") {
                row("Каталог индекса:") {
                    textField()
                        .bindText(settings::indexDirectory)
                        .comment("Путь относительно корня проекта. По умолчанию .agents/graphify.")
                        .validationOnApply {
                            if (relativeIndexPath(it.text) == null) error("Укажите каталог внутри проекта.")
                            else null
                        }
                }
            }
            row {
                checkBox("Уведомлять, когда граф требует обновления")
                    .bindSelected(settings::notificationsEnabled)
            }
            row {
                checkBox("Предлагать настройку Graphify при открытии проекта")
                    .bindSelected(settings::onboardingEnabled)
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
                    textField().bindText(settings::pythonPath)
                        .comment("Абсолютный путь к Python с graphifyy 0.9.96.")
                        .validationOnApply {
                            if (runCatching { Path.of(it.text.trim()).isAbsolute }.getOrDefault(false)) null
                            else error("Укажите абсолютный путь к Python.")
                        }
                }
                row {
                    button("Мастер окружения") {
                        graphify.run("capabilities", resultAction = { showEnvironmentWizard(project, it) })
                    }.comment("Проверяет сохранённый путь к Python и предлагает команду установки компонентов.")

                }
            }
            group("Семантическая индексация") {
                row("URL API:") {
                    cell(urlField).bindText(settings::providerUrl)
                        .comment("OpenAI-совместимый HTTPS URL. Пустое поле оставляет режим «Только код».")
                        .validationOnApply {
                            val text = it.text.trim()
                            val uri = runCatching { URI(text) }.getOrNull()
                            if (text.isEmpty() || uri?.scheme == "https" && uri.host != null &&
                                uri.userInfo == null && uri.query == null && uri.fragment == null) null
                            else error("Укажите HTTPS URL API без учётных данных или параметров.")
                        }
                }
                row("Модель:") {
                    cell(modelField)
                    button("Загрузить модели") { checkProvider(loadModels = true) }
                }
                row("Тайм-аут запроса, с:") {
                    textField().bindText(settings::providerTimeout).validationOnApply {
                        if (it.text.trim().toIntOrNull() in 1..600) null else error("От 1 до 600 секунд.")
                    }
                }
                row("Параллельные запросы:") {
                    textField().bindText(settings::providerConcurrency).validationOnApply {
                        if (it.text.trim().toIntOrNull() in 1..8) null else error("От 1 до 8 запросов.")
                    }
                }
                row("Новый ключ API:") {
                    passwordField().also { token = it.component }
                        .comment("Сохраните изменения, чтобы записать ключ в хранилище паролей PhpStorm.")
                }
                row {
                    button("Удалить сохранённый ключ") { graphify.storeToken(null) }
                    button("Проверить модель") { checkProvider(loadModels = false) }
                }
                row { cell(feedback) }
            }
            onIsModified { selectedModel() != settings.providerModel }
            onIsModified { token?.password?.let { value ->
                value.isNotEmpty().also { value.fill('\u0000') }
            } ?: false }
            onReset {
                token?.text = ""
                modelField.model = javax.swing.DefaultComboBoxModel()
                modelField.editor.item = settings.providerModel
                feedback.text = ""
            }
            onApply {
                settings.providerModel = selectedModel()
                token?.password?.let {
                    if (it.isNotEmpty()) graphify.storeToken(String(it))
                    it.fill('\u0000')
                }
                token?.text = ""
                graphify.refreshNow()
            }
        }
    }
}
