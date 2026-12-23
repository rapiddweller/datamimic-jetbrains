// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.WelcomeScreen
import com.intellij.openapi.wm.WelcomeScreenTab
import com.intellij.openapi.wm.WelcomeTabFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.JBColor
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.rapiddweller.datamimic.core.PlatformProject
import com.rapiddweller.datamimic.core.workspace.OrphanFolder
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Color
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JTree
import javax.swing.SwingConstants
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** What a row of the DATAMIMIC project list stands for. */
sealed interface PlatformNode {
    /** A platform project. [copy] is its local copy, or null when it is not downloaded. */
    data class ProjectNode(val project: PlatformProject, val copy: ProjectFolder? = null) : PlatformNode

    /** A local copy whose platform project is deleted, or that the user cannot reach now. */
    class GoneNode(val orphan: OrphanFolder) : PlatformNode

    /** The heading of the local copies that are not on the platform. */
    data class Group(val text: String) : PlatformNode

    data class Message(val text: String, val action: MessageAction? = null) : PlatformNode
}

enum class MessageAction { SIGN_IN, RETRY }

/** Swing tree node that only ever carries a [PlatformNode]. */
internal class PlatformTreeNode(val node: PlatformNode) : DefaultMutableTreeNode(node) {
    /** The number of files of the local copy that are not on the platform; null until they are counted. */
    @Volatile var changes: Int? = null
}

/** Lifecycle owner for the tool window's coroutines of one IDE project. */
@Service(Service.Level.PROJECT)
class ToolWindowScope(val scope: CoroutineScope) : Disposable {
    override fun dispose() = Unit
}

class ProjectsToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ProjectsPanel(project, project.getService(ToolWindowScope::class.java).scope)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(panel, "Projects", false))
    }
}

/** The DATAMIMIC entry of the Welcome screen, to sign in and open a platform project before any project is open. */
class DatamimicWelcomeTabFactory : WelcomeTabFactory {
    override fun createWelcomeTabs(welcomeScreen: WelcomeScreen, parentDisposable: Disposable): List<WelcomeScreenTab> = listOf(object : WelcomeScreenTab {
        private val component by lazy {
            val platform = DatamimicPlatform.getInstance()
            val scope = CoroutineScope(SupervisorJob(platform.scope.coroutineContext.job))
            Disposer.register(parentDisposable) { scope.cancel() }
            ProjectsPanel(null, scope)
        }
        private val key = JLabel("DATAMIMIC", IconLoader.getIcon("/icons/datamimic.svg", DatamimicWelcomeTabFactory::class.java), SwingConstants.LEADING)

        override fun getKeyComponent(parentComponent: JComponent): JComponent = key

        override fun getAssociatedComponent(): JComponent = component
    })
}

/** Sign-in and the platform's projects; [project] is null on the Welcome screen. */
internal class ProjectsPanel(private val project: Project?, private val scope: CoroutineScope) : SimpleToolWindowPanel(true, true) {
    private val platform = DatamimicPlatform.getInstance()
    private val active = project?.activeProject()
    internal val projectActionsVisible = project != null
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model).apply {
        isRootVisible = false
        showsRootHandles = false
        cellRenderer = NodeRenderer { active?.identity?.projectId }
    }
    private val operations = PlatformOperations(project, scope, active, ::selectedNode, refresh = { loadProjects() })
    internal val toolbarActions = DefaultActionGroup(
        action("Sign In…", AllIcons.General.User, { it is AuthState.SignedOut }, ::signIn),
        action("Refresh", AllIcons.Actions.Refresh, ::isSignedIn) { loadProjects() },
        operations.cleanUp,
    )
    internal val contextActions = DefaultActionGroup(
        operations.openProject,
        operations.download,
        operations.reveal,
        operations.deleteLocalCopy,
    )
    private var loadJob: Job? = null

    init {
        // WHY: generating acts on a project window, which the Welcome screen does not have.
        if (projectActionsVisible) {
            toolbarActions.addAll(Separator.getInstance(), operations.generate)
            contextActions.add(operations.generate)
        }
        toolbarActions.addAll(Separator.getInstance(), action("Sign Out", AllIcons.Actions.Exit, ::isSignedIn) { operations.signOut() })
        toolbar = ActionManager.getInstance().createActionToolbar("DatamimicProjects", toolbarActions, true)
            .also { it.targetComponent = this }
            .component
        PopupHandler.installPopupMenu(tree, contextActions, "DatamimicProjectsPopup")
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount != 2) return
                when (val node = selectedNode()) {
                    is PlatformNode.ProjectNode -> operations.openProject(node.project)
                    is PlatformNode.Message -> node.action?.let(::runMessageAction)
                    is PlatformNode.GoneNode, is PlatformNode.Group, null -> Unit
                }
            }
        })
        setContent(ScrollPaneFactory.createScrollPane(tree, true))
        scope.launch(Dispatchers.EDT) { platform.state.collect(::render) }
    }

    private fun render(state: AuthState) {
        when (state) {
            AuthState.Unknown -> showMessage(PlatformNode.Message("Checking sign-in…"))
            is AuthState.SignedOut -> {
                loadJob?.cancel()
                showMessage(PlatformNode.Message(state.notice ?: "Sign in to browse your DATAMIMIC projects.", MessageAction.SIGN_IN))
                if (state.notice != null) showMessageRow(PlatformNode.Message("Sign in…", MessageAction.SIGN_IN))
            }
            is AuthState.SignedIn -> loadProjects()
        }
    }

    private fun runMessageAction(action: MessageAction) = when (action) {
        MessageAction.SIGN_IN -> signIn()
        MessageAction.RETRY -> loadProjects()
    }

    private fun signIn() {
        scope.launch(Dispatchers.EDT) { signInInteractively(project) }
    }

    private fun loadProjects() {
        loadJob?.cancel()
        loadJob = scope.launch(Dispatchers.EDT) {
            showMessage(PlatformNode.Message("Loading projects…"))
            try {
                val origin = (platform.state.value as? AuthState.SignedIn)?.origin ?: return@launch
                val projects = withContext(Dispatchers.IO) { platform.projects.list() }
                val downloaded = withContext(Dispatchers.IO) { runCatching { platform.localCopies.downloaded(origin) }.getOrDefault(emptyMap()) }
                root.removeAllChildren()
                tree.showsRootHandles = false
                if (projects.isEmpty()) root.add(PlatformTreeNode(PlatformNode.Message("No projects yet.")))
                // WHY: the local copies are what the user works with; the platform order stays inside each part.
                // Order: opening, downloaded, not downloaded. The gone group goes above them later.
                val activeId = active?.identity?.projectId
                val rows = projects.sortedBy { listPlace(it.id, activeId, downloaded.keys) }
                    .map { PlatformTreeNode(PlatformNode.ProjectNode(it, downloaded[it.id])) }
                rows.forEach(root::add)
                model.reload()
                // WHY: the gone copies need one platform round trip each; the list must not wait for them.
                coroutineScope {
                    launch { countChanges(rows) }
                    val gone = withContext(Dispatchers.IO) { runCatching { platform.localCopies.gone(origin, projects) }.getOrDefault(emptyList()) }
                    if (gone.isNotEmpty()) {
                        val goneRows = gone.map { PlatformTreeNode(PlatformNode.GoneNode(it)) }
                        val group = PlatformTreeNode(PlatformNode.Group("Not on the platform (${goneRows.size})"))
                        goneRows.forEach(group::add)
                        // WHY: the gone copies need a decision, so they come first and open.
                        root.insert(group, 0)
                        tree.showsRootHandles = true
                        model.nodesWereInserted(root, intArrayOf(0))
                        tree.expandPath(TreePath(arrayOf<Any>(root, group)))
                        countChanges(goneRows)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showMessage(PlatformNode.Message(e.message ?: "Could not load projects.", MessageAction.RETRY))
            }
        }
    }

    /** Counts the local changes of each copy in the background, and updates its row when the count is ready. */
    private suspend fun countChanges(rows: List<PlatformTreeNode>) {
        for (row in rows) {
            val (folder, projectId) = when (val node = row.node) {
                is PlatformNode.ProjectNode -> (node.copy ?: continue) to node.project.id
                is PlatformNode.GoneNode -> node.orphan.folder to node.orphan.identity.projectId
                else -> continue
            }
            val count = withContext(Dispatchers.IO) { runCatching { platform.localCopies.localChanges(folder, projectId).size }.getOrNull() }
            row.changes = count ?: -1
            model.nodeChanged(row)
        }
    }


    private fun showMessage(message: PlatformNode.Message) {
        root.removeAllChildren()
        root.add(PlatformTreeNode(message))
        model.reload()
    }

    private fun showMessageRow(message: PlatformNode.Message) {
        root.add(PlatformTreeNode(message))
        model.reload()
    }

    private fun selectedNode(): PlatformNode? = when (val selected = tree.lastSelectedPathComponent) {
        is PlatformTreeNode -> selected.node
        else -> null
    }

    private fun isSignedIn(state: AuthState) = state is AuthState.SignedIn

    private fun action(text: String, icon: Icon, enabledWhen: (AuthState) -> Boolean, perform: () -> Unit) =
        object : DumbAwareAction(text, null, icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.BGT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabledAndVisible = enabledWhen(platform.state.value)
            }

            override fun actionPerformed(e: AnActionEvent) = perform()
        }
}

/** The place of a platform project in the list: 0 opening, 1 downloaded, 2 not downloaded. */
internal fun listPlace(projectId: String, activeId: String?, downloaded: Set<String>): Int = when {
    projectId !in downloaded -> 2
    projectId == activeId -> 0
    else -> 1
}

private class NodeRenderer(private val activeProjectId: () -> String?) : ColoredTreeCellRenderer() {
    override fun customizeCellRenderer(
        tree: JTree,
        value: Any?,
        selected: Boolean,
        expanded: Boolean,
        leaf: Boolean,
        row: Int,
        hasFocus: Boolean,
    ) {
        if (value !is PlatformTreeNode) return
        when (val node = value.node) {
            is PlatformNode.ProjectNode -> {
                val thisWindow = node.project.id == activeProjectId()
                val place = when {
                    node.copy == null -> Place.NOT_DOWNLOADED
                    thisWindow -> Place.THIS_WINDOW
                    else -> Place.DOWNLOADED
                }
                // WHY: a project that is only on the platform looks faded, so the local copies stand out at a glance.
                icon = if (place == Place.NOT_DOWNLOADED) NOT_DOWNLOADED_ICON else AllIcons.Nodes.Module
                val nameStyle = when (place) {
                    Place.NOT_DOWNLOADED -> SimpleTextAttributes.GRAYED_ATTRIBUTES
                    Place.THIS_WINDOW -> SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                    Place.DOWNLOADED -> SimpleTextAttributes.REGULAR_ATTRIBUTES
                }
                append(node.project.name, nameStyle)
                append("  ${place.text}", place.style)
                if (node.copy != null) append(" · ${changes(value.changes)}", changesAttributes(value.changes))
            }
            is PlatformNode.GoneNode -> {
                icon = AllIcons.General.Warning
                append(node.orphan.identity.projectName)
                append("  ${goneText(node.orphan.availability)} · ${changes(value.changes)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                toolTipText = node.orphan.folder.root.toString()
            }
            is PlatformNode.Group -> {
                icon = AllIcons.Nodes.Folder
                append(node.text, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            }
            is PlatformNode.Message -> append(node.text, if (node.action != null) SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }
}

/** Where a platform project is on this computer, with the color of its state text. */
private enum class Place(val text: String, val style: SimpleTextAttributes) {
    NOT_DOWNLOADED("not downloaded", SimpleTextAttributes.GRAYED_ATTRIBUTES),
    DOWNLOADED("downloaded", SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor(Color(0x3E8635), Color(0x6AAB73)))),
    THIS_WINDOW("opening", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(Color(0x2F65CA), Color(0x548AF7)))),
}

private val NOT_DOWNLOADED_ICON: Icon = IconLoader.getDisabledIcon(AllIcons.Nodes.Module)

private fun changes(count: Int?): String = when (count) {
    null -> "checking…"
    -1 -> "cannot read the folder"
    else -> changesText(count)
}

/** A copy with files that are not on the platform stands out; the user can lose them. */
private fun changesAttributes(count: Int?): SimpleTextAttributes =
    if (count != null && count > 0) SimpleTextAttributes.ERROR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES
