package graphify

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI

internal fun showEnvironmentWizard(project: Project, status: String, prepare: () -> Unit) {
    val dialog = object : DialogWrapper(project) {
        init {
            title = "Мастер окружения Graphify"
            setOKButtonText("Подготовить окружение")
            setCancelButtonText("Закрыть")
            init()
        }

        override fun createCenterPanel() = JBScrollPane(JBTextArea(
            "$status\n\nПри необходимости мастер загрузит Python с GitHub и пакеты с PyPI. " +
                "Окружение будет сохранено в каталоге PhpStorm."
        ).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
            caretPosition = 0
        }).apply { preferredSize = JBUI.size(600, 220) }
    }
    if (dialog.showAndGet()) prepare()
}
