package graphify

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ide.CopyPasteManager
import java.awt.datatransfer.StringSelection
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.intellij.openapi.application.EDT
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JComboBox
import javax.swing.JTextField
import javax.swing.JList
import javax.swing.ListSelectionModel
import javax.swing.JPopupMenu
import javax.swing.JPanel
import javax.swing.JTabbedPane

internal class GraphifyWindow : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val graphify = project.service<GraphifyProject>()
        val status = readOnlyText().apply {
            font = JLabel().font
            isOpaque = false
            border = JBUI.Borders.empty(2, 2, 4, 2)
        }
        val primary = JButton(IndexAction.UPDATE.label).apply {
            isEnabled = false
            putClientProperty("JButton.buttonType", "default")
            addActionListener { graphify.state.value.action?.let(graphify::runIndexAction) }
        }
        val report = readOnlyText()
        val log = readOnlyText()
        val tabs = JTabbedPane().apply {
            addTab("Отчёт", JBScrollPane(report))
            addTab("Журнал", JBScrollPane(log))
        }
        val operationStatus = JLabel()
        val actions = JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(6), 0)).apply {
            add(primary)
            add(JButton("Ещё").apply {
                addActionListener {
                    JPopupMenu().apply {
                        fun item(label: String, action: () -> Unit) {
                            add(JMenuItem(label).apply { addActionListener { action() } })
                        }
                        item("Открыть граф") { graphify.openGraph() }
                        item("Найти узел") {
                            val query = Messages.showInputDialog(project, "Символ, файл или сообщество", "Graphify", null)
                            if (query != null) graphify.run("nodes", JsonObject().apply { addProperty("query", query) },
                                resultAction = { showNodes(project, graphify, it) })
                        }
                        item("Запрос к графу") { showQuery(project, graphify) }
                        item("Подключить MCP") {
                            graphify.run("mcp", resultAction = { showMcp(project, it) })
                        }
                        item("Экспорт") { showExport(project, graphify) }
                        item("Настроить Graphify") { showGraphifySetup(project, graphify) }
                        item(IndexAction.UPDATE.label) { graphify.runIndexAction(IndexAction.UPDATE) }
                        item("Обновить документацию") { graphify.run("update-docs") }
                        item("Область индексации") {
                            graphify.run("scope", resultAction = { showScope(project, graphify, it) })
                        }
                        item("Повторить кластеризацию") { graphify.run("recluster") }
                        item("Полный реиндекс") { graphify.run("rebuild") }
                        item("Удалить индекс") {
                            if (Messages.showYesNoDialog(
                                    project, "Переместить индекс в резервную копию?", "Graphify", null
                                ) == Messages.YES) graphify.run("remove")
                        }
                        item("История и восстановление индекса") {
                            graphify.run("backups", resultAction = { showBackups(project, graphify, it) })
                        }
                        item("Проверить свежесть") { graphify.refreshNow() }
                        item("Настройки") {
                            ShowSettingsUtil.getInstance().showSettingsDialog(project, GraphifyConfigurable::class.java)
                        }
                        item("Отменить текущую операцию") { graphify.cancelOperation() }
                    }.show(this, 0, height)
                }
            })
        }
        val panel = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            border = JBUI.Borders.empty(8)
            add(JPanel(BorderLayout(0, JBUI.scale(6))).apply {
                add(actions, BorderLayout.NORTH)
                add(status, BorderLayout.CENTER)
                add(operationStatus, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer { scope.cancel() }
        toolWindow.contentManager.addContent(content)
        scope.launch {
            graphify.operationStatus.collect {
                operationStatus.text = it.lineSequence().firstOrNull().orEmpty()
                operationStatus.isVisible = it.isNotBlank()
            }
        }
        scope.launch { graphify.busy.collect { primary.isEnabled = !it && graphify.state.value.action != null } }
        scope.launch {
            graphify.state.collect {
                primary.text = it.action?.label ?: IndexAction.UPDATE.label
                primary.isEnabled = it.action != null && !graphify.busy.value
                primary.toolTipText = if (it.action == IndexAction.UPDATE)
                    "Обработать изменённые файлы кода после последнего обновления индекса."
                else it.status.lineSequence().first()
                replaceText(status, it.status)
                replaceText(report, it.report.ifEmpty { "Отчёт отсутствует." })
                replaceText(log, it.log.ifEmpty { "Журнал отсутствует." })
            }
        }
    }

    private fun showBackups(project: Project, graphify: GraphifyProject, result: JsonObject) {
        val backups = result["backups"].asJsonArray.map { it.asJsonObject }
        if (backups.isEmpty()) {
            Messages.showInfoMessage(project, "Резервных копий пока нет.", "Graphify")
            return
        }
        val labels = backups.map { backup ->
            val time = runCatching {
                java.time.OffsetDateTime.parse(backup["created"].asString)
                    .atZoneSameInstant(java.time.ZoneId.systemDefault())
                    .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss"))
            }.getOrDefault(backup["created"].asString)
            val commit = backup["commit"].takeUnless { it == null || it.isJsonNull }?.asString?.take(9) ?: "—"
            val scope = if (backup["scope_matches"].asBoolean) "область совпадает" else "область отличается"
            "$time · $commit · узлов ${backup["nodes"].asInt} · $scope · soo-deep ${backup["soo_deep_nodes"].asInt}"
        }
        val list = JList(labels.toTypedArray()).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            selectedIndex = 0
        }
        val details = readOnlyText().apply { rows = 4 }
        fun updateDetails() {
            val backup = backups.getOrNull(list.selectedIndex) ?: return
            val roots = backup["include_roots"]?.asJsonArray?.joinToString(", ") { it.asString }
            val exclude = backup["exclude"]?.asJsonArray?.joinToString(", ") { it.asString }
            details.text = "Каталоги: ${roots ?: "не записаны"}\nИсключения: ${exclude?.ifEmpty { "нет" } ?: "не записаны"}"
            details.caretPosition = 0
        }
        list.addListSelectionListener { updateDetails() }
        updateDetails()
        val dialog = object : DialogWrapper(project) {
            init {
                title = "История индекса Graphify"
                setOKButtonText("Восстановить выбранную")
                init()
            }

            override fun createCenterPanel() = JPanel(BorderLayout()).apply {
                add(JBScrollPane(list).apply { preferredSize = JBUI.size(690, 260) }, BorderLayout.CENTER)
                add(JBScrollPane(details), BorderLayout.SOUTH)
            }
        }
        if (dialog.showAndGet() && list.selectedIndex >= 0) {
            val backup = backups[list.selectedIndex]
            graphify.run("restore", JsonObject().apply { addProperty("id", backup["id"].asString) })
        }
    }

    private fun showNodes(project: Project, graphify: GraphifyProject, result: JsonObject) {
        val nodes = result["nodes"].asJsonArray.map { it.asJsonObject }
        val items = nodes.map { node ->
            val name = node["label"].asString
            val group = node["community_name"].takeUnless { it == null || it.isJsonNull }?.asString.orEmpty()
            "$name · $group"
        }
        val list = JList(items.toTypedArray()).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            if (nodes.isNotEmpty()) selectedIndex = 0
        }
        if (nodes.isEmpty()) {
            Messages.showInfoMessage(project, "Узлы не найдены.", "Graphify")
            return
        }
        val dialog = object : DialogWrapper(project) {
            init {
                title = "Узлы Graphify"
                setOKButtonText("Открыть исходник")
                init()
            }

            override fun createCenterPanel() = JBScrollPane(list).apply {
                preferredSize = JBUI.size(540, 300)
            }
        }
        if (dialog.showAndGet() && list.selectedIndex >= 0) graphify.openSource(nodes[list.selectedIndex])
    }

    private fun showQuery(project: Project, graphify: GraphifyProject) {
        val kinds = linkedMapOf("Поиск по графу" to "query", "Связи узла" to "explain",
            "Обратные зависимости" to "affected", "Путь между узлами" to "path", "Диагностика" to "diagnose")
        val kind = JComboBox(kinds.keys.toTypedArray())
        val first = JTextField(40)
        val second = JTextField(40)
        val dialog = object : DialogWrapper(project) {
            init {
                title = "Запрос к графу"
                init()
            }

            override fun createCenterPanel() = JPanel().apply {
                layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
                add(kind)
                add(JLabel("Запрос или начальный узел").apply { labelFor = first })
                add(first)
                add(JLabel("Конечный узел для поиска пути").apply { labelFor = second })
                add(second)
            }
        }
        if (dialog.showAndGet()) graphify.run("navigate", JsonObject().apply {
            addProperty("kind", kinds[kind.selectedItem as String])
            addProperty("first", first.text)
            addProperty("second", second.text)
        }, resultAction = { showText(project, "Результат Graphify", it["text"].asString) })
    }

    private fun showMcp(project: Project, result: JsonObject) {
        val configuration = com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(result["config"])
        val tools = result["tools"].asJsonArray.joinToString(", ") { it.asString }
        if (showText(project, "Graphify MCP · stdio", "Проверка пройдена. Инструменты: $tools\n\n$configuration",
                "Скопировать конфигурацию")) {
            CopyPasteManager.getInstance().setContents(StringSelection(configuration))
        }
    }

    private fun showExport(project: Project, graphify: GraphifyProject) {
        val kinds = arrayOf("html", "svg", "graphml", "obsidian", "wiki", "callflow-html", "tree", "neo4j")
        val kind = Messages.showEditableChooseDialog("Формат экспорта", "Graphify", null, kinds, kinds[0], null)
        if (kind in kinds) graphify.run("export", JsonObject().apply { addProperty("kind", kind) },
            resultAction = { showText(project, "Экспорт Graphify", it["path"].asString) })
    }

    private fun showText(project: Project, heading: String, value: String, action: String = "Готово"): Boolean {
        val area = readOnlyText().apply { text = value; caretPosition = 0 }
        return object : DialogWrapper(project) {
            init {
                title = heading
                setOKButtonText(action)
                init()
            }

            override fun createCenterPanel() = JBScrollPane(area).apply {
                preferredSize = JBUI.size(640, 400)
            }
        }.showAndGet()
    }

    private fun showScope(project: Project, graphify: GraphifyProject, result: JsonObject) {
        val include = JBTextArea(result["include_roots"].asJsonArray.joinToString("\n") { it.asString }, 4, 45)
        val exclude = JBTextArea(result["exclude"].asJsonArray.joinToString("\n") { it.asString }, 4, 45)
        val preview = readOnlyText().apply {
            rows = 8
            text = result["preview"].asJsonArray.joinToString("\n") { it.asString }
        }
        val dialog = object : DialogWrapper(project) {
            init {
                title = "Область индексации Graphify"
                init()
            }
            override fun createCenterPanel() = JPanel().apply {
                layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
                add(JLabel("Каталоги относительно корня, по одному на строку").apply { labelFor = include })
                add(JBScrollPane(include))
                add(JLabel("Шаблоны исключений, по одному на строку").apply { labelFor = exclude })
                add(JBScrollPane(exclude))
                add(JLabel("Текущая область · файлов: ${result["count"].asInt}"))
                add(JBScrollPane(preview))
            }
        }
        if (dialog.showAndGet()) {
            fun lines(text: String) = JsonArray().apply {
                text.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { add(it) }
            }
            graphify.run("save-scope", JsonObject().apply {
                add("include_roots", lines(include.text))
                add("exclude", lines(exclude.text))
            })
        }
    }

    private fun readOnlyText() = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
    }

    private fun replaceText(area: JBTextArea, text: String) {
        if (area.text == text) return
        area.text = text
        area.caretPosition = 0
    }
}
