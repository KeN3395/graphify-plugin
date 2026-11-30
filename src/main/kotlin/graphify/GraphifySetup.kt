package graphify

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.panel

internal fun showGraphifySetup(project: Project, graphify: GraphifyProject) {
    val settings = project.service<GraphifySettings>()
    val directory = JBTextField(settings.indexDirectory, 30)
    val skip = JBCheckBox("Не показывать снова", !settings.onboardingEnabled)
    val dialog = object : DialogWrapper(project) {
        init {
            title = "Настроить Graphify"
            setOKButtonText("Создать индекс")
            setCancelButtonText("Позже")
            init()
        }

        override fun createCenterPanel() = panel {
            row("Каталог индекса:") {
                cell(directory).comment("Путь относительно проекта. По умолчанию .agents/graphify.")
            }
            row { cell(skip) }
        }

        override fun getPreferredFocusedComponent() = directory

        override fun doValidate(): ValidationInfo? =
            if (relativeIndexPath(directory.text) == null)
                ValidationInfo("Укажите каталог внутри проекта.", directory)
            else null
    }
    val accepted = dialog.showAndGet()
    settings.onboardingEnabled = !skip.isSelected
    if (accepted) {
        settings.indexDirectory = directory.text
        graphify.run("initialize")
    }
}
