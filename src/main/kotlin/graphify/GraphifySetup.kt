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
    fields.writeAutomatically.isSelected = settings.syncAgentRules || !settings.state.indexUsedBefore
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
            row {
                comment("Мастер подготовит Graphify и проектный навык для агентов. " +
                    "Если Graphify ещё не установлен, плагин загрузит его из PyPI в отдельное окружение.")
            }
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
        graphify.prepareRuntime {
            fields.apply {
                settings.indexDirectory = directory
                settings.syncAgentRules = sync
                graphify.run("initialize")
                graphify.checkSkillRelease(interactive = false)
            }
        }
    }
}
