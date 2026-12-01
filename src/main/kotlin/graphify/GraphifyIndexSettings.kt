package graphify

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Panel
import java.awt.datatransfer.StringSelection

internal class GraphifyIndexFields(
    private val project: Project,
    private val graphify: GraphifyProject,
    initialDirectory: String,
    initialRoots: String = "",
) {
    val directory = com.intellij.ui.components.JBTextField(initialDirectory, 32)
    private val roots = com.intellij.ui.components.JBTextArea(initialRoots, 3, 32)
    private val exclusions = com.intellij.ui.components.JBTextArea(3, 32)
    val writeAutomatically = com.intellij.ui.components.JBCheckBox("Синхронизировать ссылку в корневом AGENTS.md")
    private var baselineRoots = initialRoots
    private var baselineExclusions = ""
    private var sequence = 0

    fun rows(panel: Panel, setup: Boolean = false) = with(panel) {
        row("Каталог индекса:") {
            cell(directory).align(AlignX.FILL).resizableColumn()
                .comment("Путь от корня проекта. По умолчанию .agents/graphify.")
        }
        row("Каталоги сканирования:") {
            scrollCell(roots).align(AlignX.FILL).resizableColumn()
                .comment("По одному каталогу на строку. Точка означает корень проекта.")
                .validationOnApply {
                    if (scopesEdited() && lines(roots.text).isEmpty()) error("Укажите хотя бы один каталог.")
                    else null
                }
        }
        row("Исключения:") {
            scrollCell(exclusions).align(AlignX.FILL).resizableColumn()
                .comment("По одному шаблону на строку.")
        }
        row {
            if (setup) writeAutomatically.text = "Добавить ссылку в корневой AGENTS.md"
            cell(writeAutomatically)
        }
        if (!setup) row {
            button("Скопировать ссылку для AGENTS.md") { copyRules() }
            button("Добавить ссылку") {
                if (Messages.showYesNoDialog(
                        project, "Добавить или обновить ссылку на инструкции Graphify в корневом AGENTS.md?",
                        "Graphify", null
                    ) == Messages.YES) writeRules()
            }
        }
    }

    fun scopesEdited(): Boolean = roots.text != baselineRoots || exclusions.text != baselineExclusions

    fun reset() {
        roots.text = baselineRoots
        exclusions.text = baselineExclusions
        val request = ++sequence
        val path = directory.text.trim()
        graphify.configureIndex(path, JsonObject()) { result ->
            if (request != sequence || path != directory.text.trim() || scopesEdited()) return@configureIndex
            if (result["state"]?.asString == "ok") populate(result)
        }
    }

    fun apply(then: (() -> Unit)? = null) {
        val data = request(save = true, write = writeAutomatically.isSelected)
        graphify.configureIndex(directory.text.trim(), data) { result ->
            if (result["state"]?.asString == "ok") {
                populate(result)
                then?.invoke()
            } else {
                showError(result)
            }
        }
    }

    fun setupRequest() = request(save = true, write = writeAutomatically.isSelected).apply {
        add("include_roots", lines(roots.text))
        add("exclude", lines(exclusions.text))
    }

    private fun copyRules() {
        graphify.configureIndex(directory.text.trim(), request(save = false, write = false).apply { addProperty("prepare_rules", true) }) { result ->
            if (result["state"]?.asString == "ok") {
                CopyPasteManager.getInstance().setContents(StringSelection(result["rules"].asString))
            } else showError(result)
        }
    }

    private fun writeRules() {
        graphify.configureIndex(directory.text.trim(), request(save = false, write = true)) { result ->
            if (result["state"]?.asString == "ok") {
                val message = if (result["rules_written"].asBoolean) "Ссылка на инструкции Graphify записана в AGENTS.md."
                else "В AGENTS.md уже есть актуальная ссылка на инструкции Graphify."
                Messages.showInfoMessage(project, message, "Graphify")
            } else showError(result)
        }
    }

    private fun request(save: Boolean, write: Boolean) = JsonObject().apply {
        addProperty("save", save)
        addProperty("write_rules", write)
        if (save && scopesEdited()) {
            add("include_roots", lines(roots.text))
            add("exclude", lines(exclusions.text))
        }
    }

    private fun populate(result: JsonObject) {
        baselineRoots = result["include_roots"].asJsonArray.joinToString("\n") { it.asString }
        baselineExclusions = result["exclude"].asJsonArray.joinToString("\n") { it.asString }
        roots.text = baselineRoots
        exclusions.text = baselineExclusions
    }

    private fun lines(text: String) = JsonArray().apply {
        text.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { add(it) }
    }

    private fun showError(result: JsonObject) {
        val message = when {
            result["state"]?.asString == "busy" -> "Индекс занят. Повторите после завершения операции."
            result["error"]?.asString == "agents-write" -> {
                val prefix = if (result["scope_saved"]?.asBoolean == true) "Область индексации сохранена. " else ""
                prefix + "Записать AGENTS.md не удалось. Проверьте права и парность маркеров блока Graphify."
            }
            else -> "Проверьте каталог индекса, пути сканирования и локальный исполнитель Graphify."
        }
        Messages.showErrorDialog(project, message, "Graphify")
    }
}
