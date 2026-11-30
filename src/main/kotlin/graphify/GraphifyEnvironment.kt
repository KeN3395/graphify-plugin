package graphify

import com.google.gson.JsonObject
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.datatransfer.StringSelection

internal fun showEnvironmentWizard(project: Project, result: JsonObject) {
    fun description(name: String, field: String) =
        if (result[field].asBoolean) "$name: доступно" else "$name: не найдено"

    val version = result["engine"]?.takeUnless { it.isJsonNull }?.asString ?: "не установлен"
    val requirements = result["required"].asString
    val python = result["python"].asString
    val quotedPython = "'" + python.replace("'", "'\"'\"'") + "'"
    val packages = "'graphifyy[mcp,openai]==$requirements' matplotlib"
    val command = if (result["pip"].asBoolean) "$quotedPython -m pip install $packages"
    else "$quotedPython -m venv \"\$HOME/.local/share/graphify-ide\" && " +
        "\"\$HOME/.local/share/graphify-ide/bin/python\" -m pip install $packages"
    val content = listOf(
        "Python ${result["python_version"].asString}",
        python,
        "Graphify: $version · требуется $requirements",
        if (result["project_mcp"].asBoolean && !result["mcp"].asBoolean)
            "MCP: доступно из каталога индекса" else description("MCP", "mcp"),
        description("OpenAI-совместимый API", "openai"),
        description("Экспорт SVG", "svg"),
        "",
        if (result["pip"].asBoolean) "Команда для установки компонентов в выбранное окружение:"
        else "У выбранного Python нет pip. Команда создаст отдельное окружение.",
        if (result["pip"].asBoolean) "" else "После установки укажите ~/.local/share/graphify-ide/bin/python в настройках.",
        command,
    ).joinToString("\n")
    val dialog = object : DialogWrapper(project) {
        init {
            title = "Мастер окружения Graphify"
            setOKButtonText("Скопировать команду")
            setCancelButtonText("Закрыть")
            init()
        }

        override fun createCenterPanel() = JBScrollPane(JBTextArea(content).apply {
            isEditable = false
            lineWrap = true
            wrapStyleWord = true
        }).apply { preferredSize = JBUI.size(630, 300) }
    }
    if (dialog.showAndGet()) CopyPasteManager.getInstance().setContents(StringSelection(command))
}
