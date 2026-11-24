package ski.chrzanow.foldableprojectview.projectView

import com.intellij.ide.projectView.ProjectView
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.asContextElement
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FileStatusListener
import com.intellij.openapi.vcs.FileStatusManager
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ski.chrzanow.foldableprojectview.Debouncer
import ski.chrzanow.foldableprojectview.FoldableProjectViewConstants.REFRESH_DELAY
import ski.chrzanow.foldableprojectview.rules.FoldableRulesResolver
import ski.chrzanow.foldableprojectview.settings.FoldableProjectSettingsListener
import ski.chrzanow.foldableprojectview.settings.ignoredFilesRule
import ski.chrzanow.foldableprojectview.settings.patternsFilePaths

/**
 * Refreshes the Project View whenever the plugin settings, file statuses (e.g., ignored files), the rule set files
 * (`.foldableprojectview.yaml`, the user `rules.yaml` and presets), or the patterns files used by the folding rules
 * (e.g., `.foldignore`) change.
 *
 * The rules are checked in background read actions, as resolving them may access the file system.
 *
 * The VCS fires the file status events in bursts (e.g., during a refresh or a checkout), so the refreshes are coalesced:
 * the Project View is restructured once, [REFRESH_DELAY] after the last event.
 * Explicit settings changes refresh it without waiting for the event bursts to stop.
 */
@Service(Service.Level.PROJECT)
class FoldableProjectViewRefresher(private val project: Project, private val coroutineScope: CoroutineScope) : Disposable {

    private val resolver by lazy { project.service<FoldableRulesResolver>() }

    private val debouncer = Debouncer(coroutineScope, REFRESH_DELAY) {
        refreshView()
    }

    init {
        project.messageBus
            .connect(this)
            .apply {
                subscribe(FoldableProjectSettingsListener.TOPIC, FoldableProjectSettingsListener { refresh() })
                subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                    override fun after(events: List<VFileEvent>) {
                        val paths = events.map(VFileEvent::getPath)
                        refreshIfNeeded {
                            // The rule set files are watched even while folding is off, as a file may switch it on.
                            if (paths.any(resolver::affects)) {
                                return@refreshIfNeeded true
                            }
                            val state = resolver.resolve()
                            if (!state.foldingEnabled) {
                                return@refreshIfNeeded false
                            }
                            val patterns = state.patternsFilePaths
                            paths.any { it.affectsPatternsFile(patterns) }
                        }
                    }
                })
            }

        FileStatusManager.getInstance(project).addFileStatusListener(object : FileStatusListener {
            override fun fileStatusesChanged() {
                refreshIfNeeded {
                    val state = resolver.resolve()
                    state.foldingEnabled && state.ignoredFilesRule?.enabled == true
                }
            }
        }, this)
    }

    /**
     * Schedules an immediate refresh for explicit settings changes, independently of the debounced VCS and VFS events.
     */
    fun refresh() {
        coroutineScope.launch(Dispatchers.EDT + ModalityState.defaultModalityState().asContextElement()) {
            refreshView()
        }
    }

    private fun refreshView() = ProjectView.getInstance(project).currentProjectViewPane?.updateFromRoot(true)

    private fun refreshIfNeeded(condition: () -> Boolean) = coroutineScope.launch {
        if (readAction { condition() }) {
            debouncer.request()
        }
    }

    override fun dispose() = Unit

    companion object {

        /**
         * Whether this path concerns a file with one of the [paths] relative to a content root, see [patternsFilePaths].
         */
        fun String.affectsPatternsFile(paths: Collection<String>) = paths.any { endsWith("/$it") }
    }
}
