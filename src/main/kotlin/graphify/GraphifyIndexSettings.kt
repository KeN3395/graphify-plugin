package graphify

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.table.JBTable
import java.nio.file.Path
import javax.swing.table.DefaultTableModel
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.icons.AllIcons
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.dsl.builder.RowLayout
import com.intellij.util.ui.JBUI
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.table.DefaultTableCellRenderer
import java.awt.Cursor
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
    private val exclusions = pathList(emptyList())
    val writeAutomatically = com.intellij.ui.components.JBCheckBox("Синхронизировать ссылку в корневом AGENTS.md")
    private var baselineRoots = entries(roots)
    private var baselineDeep = emptyList<String>()
    private var baselineExclusions = emptyList<String>()
    private var sequence = 0

    fun rows(panel: Panel, setup: Boolean = false) = with(panel) {
        row("Каталог индекса:") {
            cell(directory).comment("Путь от корня проекта. По умолчанию .agents/graphify.")
            button("Выбрать…") { chooseFolders(false).firstOrNull()?.let { directory.text = it } }
        }.layout(RowLayout.PARENT_GRID)
        row("Сканировать:") {
            cell(pathEditor(roots, "Добавить папки") { addFolders(roots) })
                .comment("Код разбирается локально. Смена папок требует полного реиндекса. Точка означает весь проект.")
                .validationOnApply {
                    if (scopesEdited() && entries(roots).isEmpty()) error("Укажите хотя бы один каталог.") else null
                }
        }.layout(RowLayout.PARENT_GRID)
        row("Области Deep:") {
            cell(pathEditor(deep, "Добавить области Deep") { addFolders(deep) })
                .comment("Дополнительный анализ через API. Выбирайте папки внутри области сканирования.")
        }.layout(RowLayout.PARENT_GRID)
        row("Исключения:") {
            cell(pathEditor(exclusions, "Исключить папки") {
                val selected = chooseFolders(true).map { "@dir:$it" }
                if (selected.isNotEmpty()) replacePaths(exclusions, (entries(exclusions) + selected).distinct())
            }).comment("Graphify уже пропускает node_modules, .git, .idea, dist, build и ряд типовых кэшей. " +
                "Добавляйте сюда исключения своего проекта. Они действуют и в обычном режиме, и в Deep.")
            button("Добавить шаблон…") {
                val pattern = Messages.showInputDialog(project, "Шаблон пути, например *.min.js", "Исключение Graphify", null)
                    ?.trim()?.takeIf(String::isNotEmpty)
                if (pattern != null) replacePaths(exclusions, (entries(exclusions) + pattern).distinct())
            }
        }.layout(RowLayout.PARENT_GRID)
        if (!setup) row {
            button("Предпросмотр индексации") { previewScope() }
        }
        if (setup) agentRows(this, setup = true)
    }

    fun agentRows(panel: Panel, setup: Boolean = false) = with(panel) {
        row {
            if (setup) writeAutomatically.text = "Добавить ссылку в корневой AGENTS.md"
            cell(writeAutomatically).apply {
                if (!setup) comment("При включении и смене каталога индекса обновляет ссылку в корневом AGENTS.md.")
            }
        }
        if (!setup) row {
            button("Копировать ссылку") { copyRules() }
            button("Добавить ссылку") {
                if (Messages.showYesNoDialog(
                        project, "Добавить или обновить ссылку на инструкции Graphify в корневом AGENTS.md?",
                        "Graphify", null
                    ) == Messages.YES) writeRules()
            }
        }
    }

    fun scopesEdited(): Boolean = entries(roots) != baselineRoots || entries(deep) != baselineDeep || entries(exclusions) != baselineExclusions

    fun reset() {
        replacePaths(roots, baselineRoots)
        replacePaths(deep, baselineDeep)
        replacePaths(exclusions, baselineExclusions)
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
        add("exclude", toJson(entries(exclusions)))
    }

    private fun previewScope() {
        val draft = setupRequest()
        if (!scopesEdited() && entries(roots).isEmpty()) {
            listOf("include_roots", "deep_roots", "exclude").forEach(draft::remove)
        }
        graphify.configureIndex(directory.text.trim(), draft, operation = "scope-preview") { result ->
            if (result["state"]?.asString == "ok") showGraphifyScopePreview(project, result)
            else showError(result)
        }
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
            add("exclude", toJson(entries(exclusions)))
        }
    }

    private fun populate(result: JsonObject) {
        baselineRoots = result["include_roots"].asJsonArray.map { it.asString }
        baselineDeep = result.getAsJsonArray("deep_roots")?.map { it.asString }.orEmpty()
        baselineExclusions = result["exclude"].asJsonArray.map { it.asString }
        replacePaths(roots, baselineRoots)
        replacePaths(deep, baselineDeep)
        replacePaths(exclusions, baselineExclusions)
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

    private fun addFolders(list: JBTable) {
        val selected = chooseFolders(true)
        if (selected.isEmpty()) return
        val old = entries(list)
        replacePaths(list, ((if (list === roots && old == listOf(".") && "." !in selected) emptyList() else old)
            + selected).distinct())
    }

    private fun removeFolders(list: JBTable) = replacePaths(list, entries(list).filterIndexed { index, _ -> !list.isRowSelected(index) })

    private fun pathEditor(list: JBTable, addLabel: String, add: () -> Unit) =
        ToolbarDecorator.createDecorator(list)
            .setAddAction { add() }
            .setAddActionName(addLabel)
            .setRemoveAction { removeFolders(list) }
            .setRemoveActionName("Убрать выбранные")
            .disableUpDownActions()
            .createPanel().apply {
                minimumSize = preferredSize
            }

    private fun pathList(paths: List<String>): JBTable {
        val tableModel = object : DefaultTableModel(arrayOf("Путь", ""), 0) {
            override fun isCellEditable(row: Int, column: Int) = false
        }
        return JBTable(tableModel).apply {
            setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
            columnSelectionAllowed = false
            tableHeader.reorderingAllowed = false
            emptyText.text = "Нет записей"
            rowHeight = maxOf(rowHeight, JBUI.scale(22))
            // The scroll pane adds its own header and the decorator adds the toolbar.
            preferredScrollableViewportSize = java.awt.Dimension(JBUI.scale(390), rowHeight * 5)
            columnModel.getColumn(0).cellRenderer = object : DefaultTableCellRenderer() {
                override fun setValue(value: Any?) {
                    val path = value as? String ?: return super.setValue(value)
                    super.setValue(when {
                        path.startsWith("@dir:") -> path.removePrefix("@dir:") + "/"
                        path.startsWith("@file:") -> path.removePrefix("@file:")
                        else -> path
                    })
                }
            }
            columnModel.getColumn(1).apply {
                maxWidth = JBUI.scale(28)
                preferredWidth = maxWidth
                cellRenderer = DefaultTableCellRenderer().apply {
                    horizontalAlignment = javax.swing.SwingConstants.CENTER
                    icon = AllIcons.Actions.Close
                    toolTipText = "Убрать путь"
                }
            }
            val closeAction = object : MouseAdapter() {
                override fun mouseClicked(event: MouseEvent) {
                    val row = rowAtPoint(event.point)
                    if (row >= 0 && columnAtPoint(event.point) == 1 &&
                        SwingUtilities.isLeftMouseButton(event) && event.clickCount == 1) {
                        tableModel.removeRow(row)
                    }
                }

                override fun mouseMoved(event: MouseEvent) {
                    cursor = if (rowAtPoint(event.point) >= 0 && columnAtPoint(event.point) == 1)
                        Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
                }

                override fun mouseExited(event: MouseEvent) {
                    cursor = Cursor.getDefaultCursor()
                }
            }
            addMouseListener(closeAction)
            addMouseMotionListener(closeAction)
            replacePaths(this, paths)
        }
    }

    private fun entries(table: JBTable) = (0 until table.rowCount).map { table.getValueAt(it, 0) as String }

    private fun replacePaths(table: JBTable, paths: List<String>) {
        (table.model as DefaultTableModel).apply {
            rowCount = 0
            paths.forEach { addRow(arrayOf(it, null)) }
        }
    }

    private fun toJson(paths: List<String>) = JsonArray().apply { paths.forEach { add(it) } }

    private fun showError(result: JsonObject) {
        val message = when {
            result["error"]?.asString == "deep-outside-scope" -> "Выберите для Deep папки внутри области сканирования."
            result["state"]?.asString == "git-required" -> "Выберите папки одного Git-репозитория с первым коммитом."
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
