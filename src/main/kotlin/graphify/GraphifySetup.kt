package graphify

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.panel

internal fun showGraphifySetup(project: Project, graphify: GraphifyProject) {
    val settings = project.service<GraphifySettings>()
    val fields = GraphifyIndexFields(project, graphify, settings.indexDirectory)
    fields.writeAutomatically.isSelected = settings.syncAgentRules
    fields.reset()
    val skip = JBCheckBox("Не показывать снова", !settings.onboardingEnabled)
    val dialog = object : DialogWrapper(project) {
        init {
            title = "Настроить Graphify"
            setOKButtonText("Создать индекс")
            setCancelButtonText("Позже")
            init()
        }

        override fun createCenterPanel() = panel {
            fields.rows(this)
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
        fields.apply {
            settings.indexDirectory = directory
            settings.syncAgentRules = sync
            graphify.run("initialize")
        }
    }
}
