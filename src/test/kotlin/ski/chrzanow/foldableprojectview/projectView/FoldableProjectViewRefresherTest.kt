package ski.chrzanow.foldableprojectview.projectView

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import ski.chrzanow.foldableprojectview.rules.isolateUserDirectory
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettings
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext

class FoldableProjectViewRefresherTest : BasePlatformTestCase() {

    private lateinit var dispatcher: PausedDispatcher
    private lateinit var scope: CoroutineScope
    private lateinit var restoreUserDirectory: () -> Unit

    override fun setUp() {
        super.setUp()
        restoreUserDirectory = isolateUserDirectory().second
        project.service<FoldableProjectSettings>().apply {
            copyFrom(FoldableProjectSettings())
            foldingEnabled = false
        }
        dispatcher = PausedDispatcher()
        scope = CoroutineScope(SupervisorJob() + dispatcher)
    }

    override fun tearDown() {
        try {
            scope.cancel()
            dispatcher.resume()
            waitFor { scope.coroutineContext.job.isCompleted }
            project.service<FoldableProjectSettings>().copyFrom(FoldableProjectSettings())
            restoreUserDirectory()
        } finally {
            super.tearDown()
        }
    }

    fun `test file status notifications defer rule resolution to the background scope`() {
        assertResolvesInBackground {
            FileStatusManager.getInstance(project).fileStatusesChanged()
        }
    }

    fun `test VFS notifications defer rule resolution to the background scope`() {
        val file = myFixture.addFileToProject("README.md", "").virtualFile

        assertResolvesInBackground {
            runWriteAction {
                file.setBinaryContent("updated".toByteArray())
            }
        }
    }

    private fun assertResolvesInBackground(publish: () -> Unit) {
        assertTrue(ApplicationManager.getApplication().isDispatchThread)
        Disposer.register(testRootDisposable, FoldableProjectViewRefresher(project, scope))
        val pending = dispatcher.pendingCount

        publish()

        PlatformTestUtil.waitWithEventsDispatching(
            "The listener must schedule its rule lookup instead of resolving rules on EDT",
            { dispatcher.pendingCount > pending },
            5,
        )
        dispatcher.resume()
        waitFor { scope.coroutineContext.job.children.count() == 1 }
    }

    private fun waitFor(condition: () -> Boolean) =
        PlatformTestUtil.waitWithEventsDispatching("Background rule lookup did not finish", condition, 5)

    private class PausedDispatcher : CoroutineDispatcher() {

        private val pending = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()

        @Volatile
        private var paused = true

        val pendingCount
            get() = pending.size

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (paused) {
                pending.add(context to block)
            } else {
                Dispatchers.Default.dispatch(context, block)
            }
        }

        fun resume() {
            paused = false
            while (true) {
                val (context, block) = pending.poll() ?: break
                Dispatchers.Default.dispatch(context, block)
            }
        }
    }
}