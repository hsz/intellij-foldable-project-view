package ski.chrzanow.foldableprojectview.projectView

import com.intellij.ide.projectView.ProjectView
import com.intellij.ide.projectView.impl.ProjectViewPane
import com.intellij.ide.scopeView.ScopeViewPane
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.psi.search.scope.ProjectFilesScope
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.ProjectViewTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ski.chrzanow.foldableprojectview.actionSystem.EnableFoldingAction
import ski.chrzanow.foldableprojectview.rules.isolateUserDirectory
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettings
import ski.chrzanow.foldableprojectview.settings.Rule
import javax.swing.Timer

class FoldableProjectViewRefreshTest : BasePlatformTestCase() {

    private lateinit var restoreUserDirectory: () -> Unit

    override fun setUp() {
        super.setUp()
        restoreUserDirectory = isolateUserDirectory().second
        project.service<FoldableProjectSettings>().apply {
            copyFrom(FoldableProjectSettings())
            rules.add(Rule("Docs", "*.md"))
        }
        myFixture.addFileToProject("README.md", "")
    }

    override fun tearDown() {
        try {
            project.service<FoldableProjectSettings>().copyFrom(FoldableProjectSettings())
            restoreUserDirectory()
        } finally {
            super.tearDown()
        }
    }

    fun `test folding toggle refreshes the displayed project tree`() {
        assertFoldingToggleRefreshes(ProjectViewPane.ID)
    }

    fun `test folding toggle refreshes the displayed scope tree`() {
        assertFoldingToggleRefreshes(ScopeViewPane.ID, ProjectFilesScope.INSTANCE.scopeId)
    }

    fun `test folding toggle refreshes during continuous rule file changes`() {
        val file = myFixture.addFileToProject(".foldableprojectview.yaml", "name: Rules").virtualFile
        var revision = 0

        assertFoldingToggleRefreshes(ProjectViewPane.ID, notify = {
            runWriteAction {
                file.setBinaryContent("name: Rules ${revision++}".toByteArray())
            }
        })
    }

    fun `test enabling folding refreshes during a continuous VCS status refresh`() {
        project.service<FoldableProjectSettings>().apply {
            foldingEnabled = false
            rules.add(Rule.ignoredFiles())
        }
        ProjectViewTestUtil.setupImpl(project, true)
        val projectView = ProjectView.getInstance(project)
        projectView.changeView(ProjectViewPane.ID)
        val pane = projectView.currentProjectViewPane!!
        pane.updateFromRoot(true)
        PlatformTestUtil.expandAll(pane.tree)
        assertFalse(PlatformTestUtil.print(pane.tree).contains("Docs"))

        val notifications = Timer(10) { FileStatusManager.getInstance(project).fileStatusesChanged() }
        notifications.start()
        try {
            toggleFolding()
            assertTrue(project.service<FoldableProjectSettings>().foldingEnabled)

            PlatformTestUtil.waitWithEventsDispatching(
                "A menu toggle must refresh the tree without waiting for VCS notifications to stop",
                { PlatformTestUtil.print(pane.tree).contains("Docs") },
                5,
            )
        } finally {
            notifications.stop()
        }
    }

    fun `test folding toggle invalidates inactive project panes`() {
        ProjectViewTestUtil.setupImpl(project, true)
        val projectView = ProjectView.getInstance(project)
        projectView.changeView(ProjectViewPane.ID)
        val projectPane = projectView.currentProjectViewPane!!
        projectPane.updateFromRoot(true)
        PlatformTestUtil.expandAll(projectPane.tree)
        assertTrue(PlatformTestUtil.print(projectPane.tree), PlatformTestUtil.print(projectPane.tree).contains("Docs"))

        projectView.changeView(ScopeViewPane.ID, ProjectFilesScope.INSTANCE.scopeId)
        val scopePane = projectView.currentProjectViewPane!!
        scopePane.updateFromRoot(true)
        PlatformTestUtil.expandAll(scopePane.tree)
        assertTrue(PlatformTestUtil.print(scopePane.tree), PlatformTestUtil.print(scopePane.tree).contains("Docs"))

        toggleFolding()
        assertFalse(project.service<FoldableProjectSettings>().foldingEnabled)
        PlatformTestUtil.waitWithEventsDispatching(
            "Disabling folding must remove the group from the displayed tree",
            { PlatformTestUtil.print(scopePane.tree).let { !it.contains("Docs") && it.contains("README.md") } },
            5,
        )

        projectView.changeView(ProjectViewPane.ID)
        PlatformTestUtil.expandAll(projectPane.tree)
        PlatformTestUtil.waitWithEventsDispatching(
            "Switching back to the Project pane must not show stale folding groups",
            { !PlatformTestUtil.print(projectPane.tree).contains("Docs") },
            5,
        )
    }

    private fun assertFoldingToggleRefreshes(paneId: String, subId: String? = null, notify: (() -> Unit)? = null) {
        project.service<FoldableProjectSettings>().foldNestedDirectories = true
        myFixture.addFileToProject("nested/guide.md", "")
        ProjectViewTestUtil.setupImpl(project, true)
        val projectView = ProjectView.getInstance(project)
        projectView.changeView(paneId, subId)
        val pane = projectView.currentProjectViewPane!!
        pane.updateFromRoot(true)
        PlatformTestUtil.expandAll(pane.tree)
        assertTrue(PlatformTestUtil.print(pane.tree), PlatformTestUtil.print(pane.tree).contains("Docs"))

        val notifications = notify?.let { notification ->
            Timer(10) { event ->
                val timer = event.source as Timer
                ApplicationManager.getApplication().invokeLater({
                    if (timer.isRunning) notification()
                }, ModalityState.nonModal())
            }
        }
        notifications?.start()
        try {
            toggleFolding()
            assertFalse(project.service<FoldableProjectSettings>().foldingEnabled)

            PlatformTestUtil.waitWithEventsDispatching(
                "Disabling folding must remove the group from the displayed tree",
                { PlatformTestUtil.print(pane.tree).let { !it.contains("Docs") && it.contains("README.md") } },
                5,
            )

            toggleFolding()
            assertTrue(project.service<FoldableProjectSettings>().foldingEnabled)

            PlatformTestUtil.waitWithEventsDispatching(
                "Enabling folding must restore the group in the displayed tree",
                { PlatformTestUtil.print(pane.tree).contains("Docs") },
                5,
            )
        } finally {
            notifications?.stop()
        }
    }

    private fun toggleFolding() {
        val action = EnableFoldingAction()
        val event = TestActionEvent.createTestEvent(action) { dataId ->
            if (dataId == "project") project else null
        }
        ActionUtil.updateAction(action, event)
        assertTrue(event.presentation.isEnabled)
        ActionUtil.performAction(action, event)
    }
}