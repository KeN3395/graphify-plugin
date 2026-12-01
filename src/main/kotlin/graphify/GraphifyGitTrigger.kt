package graphify

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener

internal class GraphifyGitTrigger : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (!isGraphifyProject(project)) return
        project.messageBus.connect().subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener {
            project.service<GraphifyProject>().refreshNow()
        })
    }
}
