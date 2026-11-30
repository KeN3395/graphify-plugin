package graphify

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.SerializablePersistentStateComponent
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import java.nio.file.InvalidPathException
import java.nio.file.Path

@Service(Service.Level.PROJECT)
@State(name = "GraphifySettings", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
internal class GraphifySettings :
    SerializablePersistentStateComponent<GraphifySettings.Values>(Values()) {

    data class Values(
        val indexDirectory: String = ".agents/graphify",
        val notificationsEnabled: Boolean = true,
    )

    var indexDirectory: String
        get() = state.indexDirectory
        set(value) { updateState { it.copy(indexDirectory = value.trim()) } }

    var notificationsEnabled: Boolean
        get() = state.notificationsEnabled
        set(value) { updateState { it.copy(notificationsEnabled = value) } }

    fun indexPath(root: Path): Path? =
        relativeIndexPath(indexDirectory)?.let(root::resolve)
}

private fun relativeIndexPath(input: String): Path? {
    val path = try {
        Path.of(input.trim()).normalize()
    } catch (_: InvalidPathException) {
        return null
    }
    return path.takeUnless { it.isAbsolute || it.toString().isEmpty() || it.startsWith("..") }
}

internal class GraphifyConfigurable(private val project: Project) : BoundConfigurable("Graphify") {
    override fun createPanel(): DialogPanel {
        val settings = project.service<GraphifySettings>()
        return panel {
            group("Индекс проекта") {
                row("Каталог индекса:") {
                    textField()
                        .bindText(settings::indexDirectory)
                        .comment("Путь относительно корня проекта. По умолчанию .agents/graphify.")
                        .validationOnApply {
                            if (relativeIndexPath(it.text) == null) error("Укажите каталог внутри проекта.")
                            else null
                        }
                }
            }
            row {
                checkBox("Уведомлять, когда граф требует обновления")
                    .bindSelected(settings::notificationsEnabled)
            }
            onApply { project.service<GraphifyProject>().refreshNow() }
        }
    }
}
