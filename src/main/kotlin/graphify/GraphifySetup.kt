package graphify

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel

internal fun showGraphifySetup(project: Project, graphify: GraphifyProject) {
    if (!isGraphifyProject(project)) return
    val settings = project.service<GraphifySettings>()
    val fields = GraphifyIndexFields(project, graphify, settings.indexDirectory, initialRoots = ".")
    fields.writeAutomatically.isSelected = settings.syncAgentRules || !settings.state.indexUsedBefore
    fields.reset()
    val skip = JBCheckBox("Не показывать снова", !settings.onboardingEnabled)
    val dialog = object : DialogWrapper(project) {
        init {
            title = "Настроить Graphify"
            setOKButtonText("Настроить и создать индекс")
            setCancelButtonText("Позже")
            init()
        }

        override fun createCenterPanel() = panel {
            row {
                comment("Мастер создаст локальный индекс и загрузит актуальный навык с GitHub. " +
                    "При необходимости мастер скачает Python и Graphify в отдельное окружение PhpStorm.")
            }
            row {
                comment("Для семантической индексации документов можно настроить " +
                    "OpenAI-совместимый API в Settings → Tools → Graphify.")
            }
            fields.rows(this, setup = true)
            row { cell(skip) }
        }

        override fun getPreferredFocusedComponent() = fields.directory

        override fun doValidate(): ValidationInfo? =
            if (relativeIndexPath(fields.directory.text) == null)
                ValidationInfo("Укажите каталог внутри проекта.", fields.directory)
            else null
    }
    val accepted = dialog.showAndGet()
    settings.onboardingEnabled = !skip.isSelected
    if (accepted) {
        val directory = fields.directory.text.trim()
        val sync = fields.writeAutomatically.isSelected
        val request = fields.setupRequest()
        fun onResult(result: com.google.gson.JsonObject) {
            val state = result["state"]?.asString
            if (state == "ok") {
                settings.indexDirectory = directory
                settings.syncAgentRules = sync
                settings.markIndexUsed()
                val currentSkill = result["skill"]?.asString == "existing"
                val release = result["skill_release"]?.takeUnless { it.isJsonNull }?.asString
                val skillError = result["skill_error"]?.takeUnless { it.isJsonNull }?.asString
                val notes = buildList {
                    when {
                        currentSkill -> add("Существующий проектный навык сохранён.")
                        skillError != null -> add("GitHub недоступен. Используется встроенный навык. " +
                            "Повторите проверку обновлений из настроек Graphify.")
                        release != null -> add("Проектный навык: $release.")
                    }
                    if (sync) add("Ссылка на инструкции добавлена в AGENTS.md.")
                    if (result["documents_pending"]?.asBoolean == true)
                        add("Семантику документов можно обновить отдельно после настройки модели.")
                }
                NotificationGroupManager.getInstance().getNotificationGroup("Graphify")
                    .createNotification("Настройка Graphify завершена", notes.joinToString("<br>")
                        .ifEmpty { "Индекс Graphify готов." }, NotificationType.INFORMATION)
                    .notify(project)
            } else {
                val reason = when {
                    state == "git-required" -> "Выберите папки одного Git-репозитория с первым коммитом."
                    state == "dirty" -> "В области индексации есть незакоммиченные изменения."
                    state == "busy" -> "Индекс занят другой операцией."
                    result["error"]?.asString == "ast-failed-sources" -> astFailureMessage(result)
                    result["error"]?.asString == "deep-outside-scope" -> "Выберите для Deep папки внутри области сканирования."
                    result["error"]?.asString == "agents-write" -> "Не удалось записать ссылку в AGENTS.md."
                    else -> result["detail"]?.takeUnless { it.isJsonNull }?.asString
                        ?: "Проверьте каталог индекса, область сканирования и окружение Graphify."
                }
                if (offerAstExclusions(project, result)) {
                    val exclusions = request.getAsJsonArray("exclude_files") ?: com.google.gson.JsonArray()
                    exclusions.addAll(result.getAsJsonArray("failed_files"))
                    request.add("exclude_files", exclusions)
                    graphify.setupProject(directory, request, ::onResult)
                } else if (result["error"]?.asString != "ast-failed-sources") {
                    Messages.showErrorDialog(project, reason, "Graphify")
                }
            }
        }
        graphify.setupProject(directory, request, ::onResult)
    }
}


internal fun astFailureMessage(result: com.google.gson.JsonObject): String {
    val count = result["failed_count"]?.asInt ?: 0
    val files = result.getAsJsonArray("failed_files")?.map { it.asString }.orEmpty()
    return buildString {
        appendLine("Graphify не смог разобрать файлов: $count.")
        for (file in files) appendLine(file)
        if (count > files.size) appendLine("В списке показаны первые ${files.size} файлов.")
        append("Проверьте эти файлы или добавьте их в исключения области индексации.")
    }
}


internal fun offerAstExclusions(project: Project, result: com.google.gson.JsonObject): Boolean {
    if (result["error"]?.asString != "ast-failed-sources") return false
    val files = result.getAsJsonArray("failed_files") ?: return false
    if (files.isEmpty) {
        Messages.showErrorDialog(project, astFailureMessage(result), "Graphify")
        return false
    }
    val count = result["failed_count"]?.asInt ?: files.size()
    val paths = JBTextArea(files.joinToString("\n") { it.asString }, minOf(files.size(), 8), 48).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        caretPosition = 0
    }
    val dialog = object : DialogWrapper(project) {
        init {
            title = "Не удалось построить индекс Graphify"
            setOKButtonText("Исключить и повторить")
            setCancelButtonText("Закрыть")
            init()
        }

        override fun createCenterPanel() = panel {
            row { label("Graphify не смог разобрать файлов: $count.") }
            row { cell(JBScrollPane(paths)).align(Align.FILL).resizableColumn() }.resizableRow()
            if (count > files.size()) row { comment("Показаны первые ${files.size()} файлов.") }
            row { comment("Кнопка добавит перечисленные файлы в исключения.") }
        }

        override fun getPreferredFocusedComponent() = paths
    }
    return dialog.showAndGet()
}
