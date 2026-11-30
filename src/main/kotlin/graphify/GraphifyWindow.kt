package graphify

import com.intellij.openapi.components.service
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
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.JTabbedPane

internal class GraphifyWindow : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val graphify = project.service<GraphifyProject>()
        val status = readOnlyText()
        val report = readOnlyText()
        val log = readOnlyText()
        val tabs = JTabbedPane().apply {
            addTab("Отчёт", JBScrollPane(report))
            addTab("Журнал", JBScrollPane(log))
        }
        val actions = JPanel().apply {
            add(JButton("Проверить").apply { addActionListener { graphify.refreshNow() } })
            add(JButton("Настройки").apply {
                addActionListener {
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, GraphifyConfigurable::class.java)
                }
            })
            add(JButton("Открыть граф").apply { addActionListener { graphify.openGraph() } })
        }
        val panel = JPanel(BorderLayout(JBUI.scale(8), JBUI.scale(8))).apply {
            border = JBUI.Borders.empty(8)
            add(status, BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
            add(actions, BorderLayout.SOUTH)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer { scope.cancel() }
        toolWindow.contentManager.addContent(content)
        scope.launch {
            graphify.state.collect {
                replaceText(status, it.status)
                replaceText(report, it.report.ifEmpty { "Отчёт отсутствует." })
                replaceText(log, it.log.ifEmpty { "Журнал отсутствует." })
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
