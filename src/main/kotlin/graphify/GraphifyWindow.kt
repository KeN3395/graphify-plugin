package graphify

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ide.CopyPasteManager
import java.awt.datatransfer.StringSelection
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.ActionLink
import com.intellij.ui.table.JBTable
import javax.swing.table.AbstractTableModel
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextField
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.AsyncProcessIcon
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import com.intellij.openapi.application.EDT
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.GridBagLayout
import java.awt.Font
import javax.swing.BoxLayout
import javax.swing.ListSelectionModel
import javax.swing.JPanel
import javax.swing.JProgressBar
import java.nio.file.Path

internal class GraphifyWindow : ToolWindowFactory, DumbAware {
    override suspend fun isApplicableAsync(project: Project) = isGraphifyProject(project)

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val graphify = project.service<GraphifyProject>()
        val headline = readOnlyText().apply {
            font = JBLabel().font.deriveFont(Font.BOLD)
            isOpaque = false
            border = JBUI.Borders.empty()
        }
        val metadata = readOnlyText().apply {
            font = headline.font.deriveFont(Font.PLAIN)
            isOpaque = false
            border = JBUI.Borders.empty()
        }
        val report = readOnlyText().apply { font = headline.font.deriveFont(Font.PLAIN) }
        val log = readOnlyText()
        val queue = readOnlyText().apply { font = headline.font.deriveFont(Font.PLAIN) }
        val queueModel = DocumentQueueTableModel()
        val queueTable = JBTable(queueModel).apply {
            setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
            autoCreateRowSorter = true
            emptyText.text = "Нет документов в очереди"
            columnModel.getColumn(0).preferredWidth = 350
            columnModel.getColumn(1).preferredWidth = 75
            columnModel.getColumn(2).preferredWidth = 95
            columnModel.getColumn(3).preferredWidth = 210
        }
        fun selectedDocuments() = queueTable.selectedRows.map { queueModel.files[queueTable.convertRowIndexToModel(it)] }
        fun openSelectedDocument() {
            val document = selectedDocuments().singleOrNull() ?: return
            graphify.openSource(JsonObject().apply { addProperty("source_file", document.path) })
        }
        queueTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (javax.swing.SwingUtilities.isLeftMouseButton(event) && event.clickCount == 2 &&
                    queueTable.rowAtPoint(event.point) >= 0) openSelectedDocument()
            }
        })
        lateinit var queueRefresh: javax.swing.JButton
        lateinit var queueUpdate: javax.swing.JButton
        lateinit var queueStop: javax.swing.JButton
        lateinit var queueOpen: javax.swing.JButton
        lateinit var queueRetry: javax.swing.JButton
        lateinit var queueDetails: javax.swing.JButton
        fun updateQueueActions() {
            val selected = selectedDocuments()
            queueOpen.isEnabled = selected.size == 1
            queueDetails.isEnabled = selected.singleOrNull()?.error != null
            queueRetry.isEnabled = queueUpdate.isEnabled && selected.isNotEmpty()
        }
        val queuePanel = JPanel(BorderLayout()).apply {
            add(panel {
                row {
                    queueRefresh = button("Проверить очередь") {
                        graphify.run("document-queue", showResult = false)
                    }.component
                    queueUpdate = button("Обновить документацию") { graphify.run("update-docs") }.component
                    queueStop = button("Остановить") {
                        queueStop.isEnabled = false
                        graphify.cancelOperation()
                    }.component.apply { isEnabled = false }
                }
                row {
                    queueOpen = button("Открыть файл") { openSelectedDocument() }.component
                    queueDetails = button("Причина ошибки") {
                        selectedDocuments().singleOrNull()?.let { showText(project, it.path, it.error.orEmpty()) }
                    }.component
                    queueRetry = button("Обработать выбранные") {
                        val paths = selectedDocuments().map(QueuedDocument::path)
                        if (paths.isNotEmpty()) graphify.run("update-docs", JsonObject().apply {
                            add("selected_documents", JsonArray().apply { paths.forEach { add(it) } })
                        })
                    }.component
                }
            }, BorderLayout.NORTH)
            val summary = JBScrollPane(queue).apply { preferredSize = JBUI.size(440, 115) }
            add(com.intellij.ui.JBSplitter(true, 0.72f).apply {
                firstComponent = JBScrollPane(queueTable)
                secondComponent = summary
            }, BorderLayout.CENTER)
        }
        queueTable.selectionModel.addListSelectionListener { updateQueueActions() }
        updateQueueActions()
        val reportPanel = JPanel(BorderLayout()).apply {
            add(panel {
                row {
                    button("Сравнить кластеризацию") {
                        graphify.run("report-preview", resultAction = { showReportPreview(project, it) })
                    }
                    button("Проверить связи") {
                        graphify.run("report-review", resultAction = { showReportConnections(project, graphify, it) })
                    }
                    button("Назвать группы через API") {
                        if (Messages.showYesNoDialog(project,
                                "Graphify отправит настроенному провайдеру названия ключевых узлов для именования групп.",
                                "Названия групп", null) == Messages.YES) graphify.run("label-report")
                    }
                }
            }, BorderLayout.NORTH)
            add(JBScrollPane(report), BorderLayout.CENTER)
        }
        val tabs = JBTabbedPane().apply {
            addTab("Отчёт", reportPanel)
            addTab("Очередь", queuePanel)
            addTab("Журнал", JBScrollPane(log))
        }
        val autoStatus = readOnlyText().apply {
            font = headline.font.deriveFont(Font.PLAIN)
            isOpaque = false
            border = JBUI.Borders.empty()
        }
        val autoLogLink = ActionLink("Запись автообновления в журнале") {
            val id = (graphify.lastAutomaticAttempt.value ?: graphify.state.value.loggedAutomaticAttempt)?.id
                ?: return@ActionLink
            val entry = Regex("(?m)^.*" + Regex.escape(id) + ".*$").find(log.text) ?: return@ActionLink
            tabs.selectedIndex = 2
            log.requestFocusInWindow()
            log.select(entry.range.first, entry.range.last + 1)
        }
        val setupTitle = JBLabel("Graphify ещё не настроен").apply { font = font.deriveFont(Font.BOLD) }
        val setupText = readOnlyText().apply {
            text = "Мастер предложит выбрать папки проекта, создаст индекс и установит навык для агента."
            columns = 26
            font = setupTitle.font.deriveFont(Font.PLAIN)
            isOpaque = false
            border = JBUI.Borders.empty()
        }
        lateinit var setupButton: javax.swing.JButton
        val setupForm = panel {
            row { cell(setupTitle) }
            row { cell(setupText).align(AlignX.FILL).resizableColumn() }
            row {
                setupButton = button("Открыть мастер настройки") {
                    graphify.runIndexAction(IndexAction.SETUP)
                }.component
            }
        }
        val setupScreen = JPanel(GridBagLayout()).apply {
            border = JBUI.Borders.empty(12)
            add(setupForm)
        }
        val setupStage = readOnlyText().apply {
            columns = 28
            font = setupTitle.font.deriveFont(Font.PLAIN)
            isOpaque = false
            border = JBUI.Borders.empty()
        }
        val setupProgress = JProgressBar()
        val setupProgressScreen = JPanel(GridBagLayout()).apply {
            border = JBUI.Borders.empty(12)
            add(panel {
                row { label("Настройка Graphify").applyToComponent { font = font.deriveFont(Font.BOLD) } }
                row { cell(setupStage).align(AlignX.FILL).resizableColumn() }
                row { cell(setupProgress).align(AlignX.FILL).resizableColumn() }
                row { button("Отменить") { graphify.cancelOperation() } }
            })
        }
        val contentLayout = CardLayout()
        val body = JPanel(contentLayout).apply {
            add(tabs, "index")
            add(setupScreen, "setup")
            add(setupProgressScreen, "setup-progress")
        }
        val operationStatus = readOnlyText().apply {
            font = headline.font.deriveFont(Font.PLAIN)
            isOpaque = false
            border = JBUI.Borders.empty()
        }
        val progress = AsyncProcessIcon("Graphify").apply {
            suspend()
            isVisible = false
        }
        val primary = object : DumbAwareAction(IndexAction.UPDATE.label, null, AllIcons.Actions.Refresh) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun displayTextInToolbar() = true

            override fun update(event: AnActionEvent) {
                val snapshot = graphify.state.value
                event.presentation.text = snapshot.action?.label ?: IndexAction.UPDATE.label
                event.presentation.description = if (snapshot.action == IndexAction.UPDATE)
                    "Обработать файлы кода, изменившиеся с последнего обновления индекса."
                else snapshot.status.lineSequence().first()
                event.presentation.isVisible = snapshot.action != IndexAction.SETUP
                event.presentation.isEnabled = snapshot.action != null && !graphify.busy.value
            }

            override fun actionPerformed(event: AnActionEvent) {
                graphify.state.value.action?.let(graphify::runIndexAction)
            }
        }
        fun action(label: String, handler: () -> Unit) = object : DumbAwareAction(label) {
            override fun actionPerformed(event: AnActionEvent) = handler()
        }
        val more = DefaultActionGroup("Действия Graphify", true).apply {
            templatePresentation.icon = AllIcons.Actions.More
            fun item(label: String, handler: () -> Unit) { add(action(label, handler)) }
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
            addSeparator()
            item(IndexAction.UPDATE.label) { graphify.runIndexAction(IndexAction.UPDATE) }
            item("Обновить области Deep") {
                graphify.run("update-docs", JsonObject().apply { addProperty("deep_only", true) })
            }
            item("Обновить документацию") { graphify.run("update-docs") }
            item("Область индексации") {
                graphify.run("scope", resultAction = { showScope(project, graphify, it) })
            }
            item("Повторить кластеризацию") { graphify.run("recluster") }
            item("Предпросмотр индексации") {
                graphify.run("scope-preview", resultAction = { showGraphifyScopePreview(project, it) })
            }
            item("Полный реиндекс") { graphify.runIndexAction(IndexAction.REBUILD) }
            item("Удалить индекс") {
                if (Messages.showYesNoDialog(
                        project, "Переместить индекс в резервную копию?", "Graphify", null
                    ) == Messages.YES) graphify.run("remove")
            }
            item("История и восстановление индекса") {
                graphify.run("backups", resultAction = { showBackups(project, graphify, it) })
            }
            addSeparator()
            item("Проверить свежесть") { graphify.refreshNow() }
            item("Настройки") {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, GraphifyConfigurable::class.java)
            }
            item("Отменить текущую операцию") { graphify.cancelOperation() }
        }
        var loadEmbeddedGraph: ((Path) -> Unit)? = null
        fun showGraph(file: Path) {
            if (!JBCefApp.isSupported()) {
                BrowserUtil.browse(file.toUri())
                return
            }
            if (loadEmbeddedGraph == null) {
                val browser = JBCefBrowser()
                val browserPanel = JPanel(BorderLayout()).apply {
                    add(panel {
                        row {
                            button("Перезагрузить граф") {
                                graphify.withGraphFile { browser.loadURL(it.toUri().toASCIIString()) }
                            }
                            button("Открыть в браузере") { graphify.withGraphFile { BrowserUtil.browse(it.toUri()) } }
                        }
                    }, BorderLayout.NORTH)
                    add(browser.component, BorderLayout.CENTER)
                }
                val graphTab = ContentFactory.getInstance().createContent(browserPanel, "Граф", false)
                graphTab.isCloseable = true
                graphTab.setDisposer {
                    loadEmbeddedGraph = null
                    Disposer.dispose(browser)
                }
                toolWindow.contentManager.addContent(graphTab)
                loadEmbeddedGraph = { path ->
                    browser.loadURL(path.toUri().toASCIIString())
                    toolWindow.contentManager.setSelectedContent(graphTab)
                }
            }
            loadEmbeddedGraph?.invoke(file)
        }
        val openGraph = object : DumbAwareAction("Открыть граф", "Показать интерактивную схему в Graphify", AllIcons.Actions.Preview) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(event: AnActionEvent) {
                val snapshot = graphify.state.value
                event.presentation.isVisible = snapshot.action != IndexAction.SETUP
                event.presentation.isEnabled = snapshot.indexSeen
            }
            override fun actionPerformed(event: AnActionEvent) = graphify.withGraphFile(::showGraph)
        }
        val toolbar = ActionManager.getInstance().createActionToolbar(
            "Graphify.ToolWindow", DefaultActionGroup(primary, openGraph, more), true
        )
        val status = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(6, 8)
            val operationRow = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
                add(progress, BorderLayout.WEST)
                add(operationStatus, BorderLayout.CENTER)
            }
            for (component in listOf(headline, metadata, autoStatus, autoLogLink, operationRow)) {
                component.alignmentX = java.awt.Component.LEFT_ALIGNMENT
                add(component)
            }
        }
        val panel = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(toolbar.component, BorderLayout.NORTH)
                add(status, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
        toolbar.targetComponent = panel
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        val content = ContentFactory.getInstance().createContent(panel, "Индекс", false)
        content.isCloseable = false
        content.setDisposer {
            scope.cancel()
            Disposer.dispose(progress)
        }
        toolWindow.contentManager.addContent(content)
        scope.launch {
            var trackingDocuments = false
            combine(graphify.state, graphify.busy, graphify.operationStatus, graphify.lastAutomaticAttempt) { snapshot, busy, message, currentAttempt ->
                val attempt = currentAttempt ?: snapshot.loggedAutomaticAttempt
                val enabled = snapshot.autoUpdateEnabled
                val automatic = when {
                    !enabled -> "Автообновление выключено."
                    attempt != null && attempt.result == null -> "Автообновление выполняется."
                    snapshot.gitState == "dirty" -> "Автообновление ждёт коммита в области индексации."
                    snapshot.gitState == "reindex" -> "Автообновление ждёт полного реиндекса."
                    snapshot.gitState == "git-required" -> "Автообновление ждёт Git-репозитория с первым коммитом."
                    snapshot.canUpdateCode && busy -> "Автообновление ждёт завершения текущей операции."
                    snapshot.canUpdateCode && currentAttempt?.waitingToRetry == true ->
                        "Автообновление повторит попытку при следующей проверке индекса."
                    snapshot.canUpdateCode && currentAttempt?.head != snapshot.head -> "Автообновление готовится к запуску."
                    snapshot.canUpdateCode -> "После ошибки доступно ручное обновление индекса."
                    snapshot.gitState in setOf("current", "stale") -> "Автообновление ждёт изменений кода."
                    else -> "Автообновление ждёт доступного индекса."
                }
                val details = attempt?.let {
                    val time = java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm:ss")
                        .withZone(java.time.ZoneId.systemDefault()).format(it.started)
                    listOfNotNull(time, it.head?.take(9), it.result).joinToString(" · ")
                }
                replaceText(autoStatus, listOfNotNull(automatic, details).joinToString("\n"))
                autoLogLink.isVisible = attempt?.result != null && attempt.id in snapshot.log
                Triple(snapshot, busy, message)
            }.collect { (snapshot, busy, message) ->
                val setup = snapshot.action == IndexAction.SETUP
                val settingUp = setup && busy
                contentLayout.show(body, when {
                    settingUp -> "setup-progress"
                    setup -> "setup"
                    else -> "index"
                })
                setupProgress.isIndeterminate = settingUp
                if (settingUp) replaceText(setupStage, message)
                setupTitle.text = if (snapshot.indexSeen) "Индекс Graphify отсутствует" else "Graphify ещё не настроен"
                setupButton.isEnabled = !busy
                headline.isVisible = !setup
                autoStatus.isVisible = !setup
                replaceText(headline, snapshot.status.lineSequence().first())
                replaceText(metadata, snapshot.status.substringAfter('\n', ""))
                metadata.isVisible = !setup && metadata.text.isNotBlank()
                val showSpinner = busy && !settingUp
                if (progress.isVisible != showSpinner) {
                    progress.isVisible = showSpinner
                    if (showSpinner) progress.resume() else progress.suspend()
                }
                replaceText(operationStatus, message)
                operationStatus.isVisible = message.isNotBlank()
                status.isVisible = !settingUp && (!setup || operationStatus.isVisible)
                queueRefresh.isEnabled = !busy
                queueUpdate.isEnabled = !busy && snapshot.action in setOf(IndexAction.DOCS, IndexAction.UPDATE) &&
                    !snapshot.canUpdateCode
                val processingDocuments = busy && graphify.documentsRunning
                queueStop.isEnabled = processingDocuments
                if (processingDocuments && !trackingDocuments) tabs.selectedComponent = queuePanel
                trackingDocuments = processingDocuments
                val files = snapshot.documentQueue.files
                if (files != queueModel.files) {
                    val selected = selectedDocuments().mapTo(mutableSetOf(), QueuedDocument::path)
                    queueModel.replace(files)
                    queueTable.clearSelection()
                    files.forEachIndexed { index, file ->
                        if (file.path in selected) {
                            val viewIndex = queueTable.convertRowIndexToView(index)
                            if (viewIndex >= 0) queueTable.addRowSelectionInterval(viewIndex, viewIndex)
                        }
                    }
                }
                updateQueueActions()
                replaceText(queue, snapshot.documentQueue.summary.ifEmpty { "Сведения об очереди пока недоступны." })
                replaceText(report, snapshot.report.ifEmpty { "Отчёт отсутствует." })
                replaceText(log, snapshot.log.ifEmpty { "Журнал отсутствует." })
                toolbar.updateActionsImmediately()
            }
        }
    }

    private fun showReportPreview(project: Project, result: JsonObject) {
        val previews = JBTabbedPane().apply {
            for (entry in result.getAsJsonArray("variants")) {
                val variant = entry.asJsonObject
                val heading = "${variant["name"].asString} · ${variant["groups"].asInt} групп"
                addTab(heading, JBScrollPane(readOnlyText().apply {
                    val hubs = variant["hub_limit"]?.takeUnless { it.isJsonNull }
                        ?.let { "\nХабы выше ${it.asInt}-го процентиля исключены из разбиения." }.orEmpty()
                    val truncated = if (variant["truncated"]?.asBoolean == true) "\nПредпросмотр сокращён." else ""
                    text = "Разрешение: ${variant["resolution"].asDouble}$hubs$truncated\n\n${variant["text"].asString}"
                    caretPosition = 0
                }))
            }
            preferredSize = JBUI.size(740, 510)
        }
        object : DialogWrapper(project) {
            init { title = "Сравнение кластеризации"; init() }
            override fun createActions() = arrayOf(okAction)
            override fun createCenterPanel() = previews
        }.show()
    }

    private fun showReportConnections(project: Project, graphify: GraphifyProject, result: JsonObject) {
        val connections = result.getAsJsonArray("connections").map { it.asJsonObject }
        if (connections.isEmpty()) {
            Messages.showInfoMessage(project, "Graphify не нашёл связей для проверки.", "Graphify")
            return
        }
        val select = ComboBox(connections.map {
            "${it["source"].asString} → ${it["target"].asString} · ${it["confidence"].asString}"
        }.toTypedArray())
        val details = readOnlyText().apply { rows = 5; columns = 59 }
        fun chosen() = connections[select.selectedIndex]
        fun file(index: Int) = chosen().getAsJsonArray("source_files").get(index).asString
        fun update() {
            val item = chosen()
            val score = item["confidence_score"]?.let { " · ${it.asString}" }.orEmpty()
            replaceText(details, "${item["relation"].asString} · ${item["confidence"].asString}$score\n" +
                "${file(0)}\n${file(1)}\n${item["why"]?.asString.orEmpty()}")
        }
        fun navigate(kind: String) {
            val connection = chosen()
            graphify.run("navigate", JsonObject().apply {
                addProperty("kind", kind)
                addProperty("first", (connection["source_id"] ?: connection["source"]).asString)
                addProperty("second", (connection["target_id"] ?: connection["target"]).asString)
            }, resultAction = { showText(project, "Результат Graphify", it["text"].asString) })
        }
        select.addActionListener { update() }
        update()
        object : DialogWrapper(project) {
            init { title = "Связи отчёта Graphify"; setOKButtonText("Закрыть"); init() }
            override fun createActions() = arrayOf(okAction)
            override fun createCenterPanel() = panel {
                row { cell(select).align(AlignX.FILL).resizableColumn() }
                row { scrollCell(details).align(AlignX.FILL).resizableColumn() }
                row {
                    button("Первый файл") { graphify.openSource(JsonObject().apply { addProperty("source_file", file(0)) }) }
                    button("Второй файл") { graphify.openSource(JsonObject().apply { addProperty("source_file", file(1)) }) }
                }
                row {
                    button("Объяснить узел") { close(CANCEL_EXIT_CODE); navigate("explain") }
                    button("Показать путь") { close(CANCEL_EXIT_CODE); navigate("path") }
                }
            }
        }.show()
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
        val list = JBList(labels.toTypedArray()).apply {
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
        val list = JBList(items.toTypedArray()).apply {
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
        val kind = ComboBox(kinds.keys.toTypedArray())
        val first = JBTextField(35)
        val second = JBTextField(35)
        val dialog = object : DialogWrapper(project) {
            init {
                title = "Запрос к графу"
                init()
            }

            override fun createCenterPanel() = panel {
                row("Действие:") { cell(kind).align(AlignX.FILL).resizableColumn() }
                row("Запрос или начальный узел:") { cell(first).align(AlignX.FILL).resizableColumn() }
                row("Конечный узел:") {
                    cell(second).align(AlignX.FILL).resizableColumn().comment("Для поиска пути между узлами.")
                }
            }

            override fun getPreferredFocusedComponent() = first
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
            override fun createCenterPanel() = panel {
                row { label("Каталоги относительно корня") }
                row {
                    cell(JBScrollPane(include)).align(AlignX.FILL).resizableColumn()
                        .comment("По одному каталогу на строку.")
                }
                row { label("Шаблоны исключений") }
                row {
                    cell(JBScrollPane(exclude)).align(AlignX.FILL).resizableColumn()
                        .comment("По одному шаблону на строку.")
                }
                row { label("Текущая область · файлов: ${result["count"].asInt}") }
                row {
                    cell(JBScrollPane(preview)).align(Align.FILL).resizableColumn()
                }.resizableRow()
            }

            override fun getPreferredFocusedComponent() = include
        }
        if (dialog.showAndGet()) {
            fun lines(text: String) = JsonArray().apply {
                text.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { add(it) }
            }
            val settings = project.service<GraphifySettings>()
            graphify.configureIndex(settings.indexDirectory, JsonObject().apply {
                addProperty("save", true)
                addProperty("write_rules", settings.syncAgentRules)
                add("include_roots", lines(include.text))
                add("exclude", lines(exclude.text))
            }) { result ->
                val message = when {
                    result["state"]?.asString == "ok" -> "Область индексации сохранена."
                    result["error"]?.asString == "agents-write" -> "Не удалось обновить ссылку в AGENTS.md."
                    result["state"]?.asString == "busy" -> "Индекс занят. Повторите после завершения операции."
                    else -> "Не удалось сохранить область индексации. Проверьте пути и исключения."
                }
                if (result["state"]?.asString == "ok") Messages.showInfoMessage(project, message, "Graphify")
                else Messages.showErrorDialog(project, message, "Graphify")
            }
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


private class DocumentQueueTableModel : AbstractTableModel() {
    var files: List<QueuedDocument> = emptyList()
        private set

    fun replace(rows: List<QueuedDocument>) {
        files = rows
        fireTableDataChanged()
    }

    override fun getRowCount() = files.size
    override fun getColumnCount() = 4
    override fun getColumnName(column: Int) = listOf("Документ", "Размер", "Статус", "Причина ошибки")[column]
    override fun getValueAt(row: Int, column: Int): String {
        val file = files[row]
        return when (column) {
            0 -> file.path
            1 -> file.size?.let(com.intellij.openapi.util.text.StringUtil::formatFileSize).orEmpty()
            2 -> file.status
            else -> file.error.orEmpty()
        }
    }
}


internal fun showGraphifyScopePreview(project: Project, result: JsonObject, rebuilding: Boolean = false): Boolean {
    val groups = result.getAsJsonObject("groups")
    val previews = JBTabbedPane()
    for ((id, title) in listOf(
        "code" to "Код", "documents" to "Документация", "deep" to "Deep", "excluded" to "Исключено",
    )) {
        val group = groups.getAsJsonObject(id)
        val count = group["count"].asInt
        val paths = group.getAsJsonArray("paths").map { it.asString }
        val text = JBTextArea().apply {
            isEditable = false
            this.text = buildString {
                if (paths.isEmpty()) appendLine("Нет файлов.")
                if (paths.size < count) appendLine("Показано ${paths.size} из $count файлов.")
                paths.forEach { appendLine(it) }
            }
            caretPosition = 0
        }
        previews.addTab("$title ($count)", JBScrollPane(text))
    }
    val dialog = object : DialogWrapper(project) {
        init {
            title = "Предпросмотр индексации"
            setOKButtonText(if (rebuilding) "Переиндексировать" else "Готово")
            init()
        }

        override fun createActions() = if (rebuilding) arrayOf(okAction, cancelAction) else arrayOf(okAction)

        override fun createCenterPanel() = JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            preferredSize = JBUI.size(690, 420)
            val commit = result["head"].asString.take(9)
            add(JBLabel("Файлы из Git · $commit"), BorderLayout.NORTH)
            add(previews, BorderLayout.CENTER)
        }
    }
    return dialog.showAndGet()
}
