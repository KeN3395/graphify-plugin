package graphify

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.components.JBList
import java.nio.file.Path
import javax.swing.DefaultListModel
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
    private val roots = pathList(initialRoots.lines().filter(String::isNotBlank))
    private val deep = pathList(emptyList())
    private val exclusions = com.intellij.ui.components.JBTextArea(3, 32)
    val writeAutomatically = com.intellij.ui.components.JBCheckBox("Синхронизировать ссылку в корневом AGENTS.md")
    private var baselineRoots = entries(roots)
    private var baselineDeep = emptyList<String>()
    private var baselineExclusions = ""
    private var sequence = 0

    fun rows(panel: Panel, setup: Boolean = false) = with(panel) {
        row("Каталог индекса:") {
            cell(directory).align(AlignX.FILL).resizableColumn()
                .comment("Путь от корня проекта. По умолчанию .agents/graphify.")
            button("Выбрать…") { chooseFolders(false).firstOrNull()?.let { directory.text = it } }
        }
        row("Каталоги сканирования:") {
            scrollCell(roots).align(AlignX.FILL).resizableColumn()
                .comment("Код разбирается локально. Смена папок потребует полного реиндекса. Точка означает весь проект.")
                .validationOnApply {
                    if (scopesEdited() && entries(roots).isEmpty()) error("Укажите хотя бы один каталог.") else null
                }
        }
        row {
            button("Добавить папки…") { addFolders(roots) }
            button("Убрать выбранные") { removeFolders(roots) }
        }
        row("Области Deep:") {
            scrollCell(deep).align(AlignX.FILL).resizableColumn()
                .comment("Deep ищет дополнительные смысловые связи через настроенный API. Выберите подпапки области сканирования. Пустой список оставляет обычный режим.")
        }
        row {
            button("Добавить области Deep…") { addFolders(deep) }
            button("Убрать выбранные") { removeFolders(deep) }
        }
        row("Исключения:") {
            scrollCell(exclusions).align(AlignX.FILL).resizableColumn()
                .comment("По одному шаблону на строку. Исключённые файлы пропускаются в обычном режиме и в Deep.")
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

    fun scopesEdited(): Boolean = entries(roots) != baselineRoots || entries(deep) != baselineDeep || exclusions.text != baselineExclusions

    fun reset() {
        replacePaths(roots, baselineRoots)
        replacePaths(deep, baselineDeep)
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
        add("include_roots", toJson(entries(roots)))
        add("deep_roots", toJson(entries(deep)))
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
            add("include_roots", toJson(entries(roots)))
            add("deep_roots", toJson(entries(deep)))
            add("exclude", lines(exclusions.text))
        }
    }

    private fun populate(result: JsonObject) {
        baselineRoots = result["include_roots"].asJsonArray.map { it.asString }
        baselineDeep = result.getAsJsonArray("deep_roots")?.map { it.asString }.orEmpty()
        baselineExclusions = result["exclude"].asJsonArray.joinToString("\n") { it.asString }
        replacePaths(roots, baselineRoots)
        replacePaths(deep, baselineDeep)
        exclusions.text = baselineExclusions
    }

    private fun lines(text: String) = JsonArray().apply {
        text.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { add(it) }
    }

    private fun chooseFolders(multiple: Boolean): List<String> {
        val base = project.basePath?.let { Path.of(it).toRealPath() } ?: return emptyList()
        val folder = LocalFileSystem.getInstance().findFileByNioFile(base)
        val descriptor = if (multiple) FileChooserDescriptorFactory.createMultipleFoldersDescriptor()
            else FileChooserDescriptorFactory.createSingleFolderDescriptor()
        val selected = FileChooser.chooseFiles(descriptor, project, folder)
        return selected.mapNotNull { file ->
            val path = runCatching { file.toNioPath().toRealPath() }.getOrNull() ?: return@mapNotNull null
            if (!path.startsWith(base)) {
                Messages.showErrorDialog(project, "Выберите папку внутри проекта.", "Graphify")
                return@mapNotNull null
            }
            base.relativize(path).toString().replace(java.io.File.separatorChar, '/').ifEmpty { "." }
        }
    }

    private fun addFolders(list: JBList<String>) {
        val selected = chooseFolders(true)
        if (selected.isEmpty()) return
        val old = entries(list)
        replacePaths(list, ((if (list === roots && old == listOf(".") && "." !in selected) emptyList() else old)
            + selected).distinct())
    }

    private fun removeFolders(list: JBList<String>) = replacePaths(list, entries(list) - list.selectedValuesList.toSet())

    private fun pathList(paths: List<String>) = JBList<String>(DefaultListModel()).apply {
        visibleRowCount = 3
        replacePaths(this, paths)
    }

    private fun entries(list: JBList<String>) = (0 until list.model.size).map(list.model::getElementAt)

    private fun replacePaths(list: JBList<String>, paths: List<String>) {
        (list.model as DefaultListModel<String>).apply {
            clear()
            paths.forEach(::addElement)
        }
    }

    private fun toJson(paths: List<String>) = JsonArray().apply { paths.forEach { add(it) } }

    private fun showError(result: JsonObject) {
        val message = when {
            result["error"]?.asString == "deep-outside-scope" -> "Выберите для Deep папки внутри области сканирования."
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
