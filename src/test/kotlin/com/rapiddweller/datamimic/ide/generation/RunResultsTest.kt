// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide.generation

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.rapiddweller.datamimic.core.FakePlatform
import com.rapiddweller.datamimic.core.PlatformHttp
import com.rapiddweller.datamimic.core.SessionService
import com.rapiddweller.datamimic.core.generation.ArtifactDownload
import com.rapiddweller.datamimic.core.generation.ArtifactService
import com.rapiddweller.datamimic.core.generation.GenerationApi
import com.rapiddweller.datamimic.core.generation.GenerationRun
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.ide.AuthState
import com.rapiddweller.datamimic.ide.DatamimicPlatform
import com.rapiddweller.datamimic.ide.LoginInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import java.awt.Component
import java.awt.Container
import java.net.http.HttpClient
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JComboBox
import javax.swing.JLabel

class RunResultsTest : BasePlatformTestCase() {
    fun `test artifact publication holds the unsaved check in the IDE write action`() {
        val platform = FakePlatform()
        val client = HttpClient.newHttpClient()
        val target = Files.createTempFile("artifact-download", ".bin")
        val protected = AtomicBoolean()
        platform.artifactPayload = byteArrayOf(0, -1, 3, 4)
        try {
            val sessions = SessionService(client, { null }, {})
            sessions.login(platform.origin, "ada@example.com", "secret")
            val api = GenerationApi(PlatformHttp(client, sessions, "artifact-test"))
            val future = CompletableFuture.runAsync {
                ArtifactService(api, "p1").download("generation-1", ArtifactDownload.One("result.bin"), target, null, { true }, {
                    protected.set(ApplicationManager.getApplication().isWriteAccessAllowed())
                    false
                }, writeActionPublication)
            }

            PlatformTestUtil.waitWithEventsDispatching("artifact publication did not finish", future::isDone, 5)
            future.get()
            assertTrue(protected.get())
            assertArrayEquals(platform.artifactPayload, Files.readAllBytes(target))
        } finally {
            Files.deleteIfExists(target)
            client.shutdownNow()
            platform.close()
        }
    }

    fun `test log update retains manual scroll position and follows the end`() {
        lateinit var area: JBTextArea
        lateinit var scroll: JBScrollPane
        var middle = 0
        val retained = AtomicBoolean()
        runInEdtAndWait {
            area = JBTextArea(lines(100))
            scroll = JBScrollPane(area).apply { setSize(200, 100) }
            scroll.doLayout()
            val bar = scroll.verticalScrollBar

            bar.value = bar.maximum / 2
            middle = bar.value
            updateOutput(scroll, area, lines(110))
            javax.swing.SwingUtilities.invokeLater {
                scroll.doLayout()
                retained.set(middle == scroll.verticalScrollBar.value)
            }
        }
        PlatformTestUtil.waitWithEventsDispatching("manual scroll position was not retained", retained::get, 5)

        val followed = AtomicBoolean()
        runInEdtAndWait {
            val bar = scroll.verticalScrollBar
            bar.value = bar.maximum
            updateOutput(scroll, area, lines(120))
            javax.swing.SwingUtilities.invokeLater {
                scroll.doLayout()
                followed.set(bar.maximum - bar.visibleAmount == bar.value)
            }
        }
        PlatformTestUtil.waitWithEventsDispatching("log did not follow its end", followed::get, 5)
        assertTrue(followed.get())
    }

    fun `test native result renders empty preview and artifacts`() {
        val platform = FakePlatform()
        val client = HttpClient.newHttpClient()
        val scope = CoroutineScope(SupervisorJob())
        val stored = arrayOfNulls<String>(1)
        var console: NativeGenerationConsole? = null
        try {
            platform.generationStatus = "SUCCESS"
            val sessions = SessionService(client, { stored[0] }, { stored[0] = it })
            sessions.login(platform.origin, "ada@example.com", "secret")
            val run = GenerationRun(GenerationApi(PlatformHttp(client, sessions, "binding")), "p1", "generation-1")
            val handler = ServerGenerationProcessHandler({}, {})
            runInEdtAndWait {
                handler.startNotify()
                console = NativeGenerationConsole(project, "Payments", scope, handler)
                assertTrue(checkNotNull(console).attach(run))
            }

            val previewReady = AtomicBoolean()
            PlatformTestUtil.waitWithEventsDispatching("empty preview was not rendered unavailable", {
                runInEdtAndWait {
                    val tabs = tabbedPane(checkNotNull(console))
                    val index = tabs?.indexOfTab("Preview") ?: -1
                    previewReady.set(index >= 0 && textArea(checkNotNull(tabs).getComponentAt(index))?.text == "Preview unavailable.")
                }
                previewReady.get()
            }, 5)
            runInEdtAndWait {
                val preview = checkNotNull(tabbedPane(checkNotNull(console)))
                val previewComponent = preview.getComponentAt(preview.indexOfTab("Preview"))
                assertTrue(textArea(previewComponent)?.text == "Preview unavailable.")
                assertTrue(preview.indexOfTab("Artifacts") >= 0)
            }
        } finally {
            console?.let { runInEdtAndWait(it::dispose) }
            scope.cancel()
            client.shutdownNow()
            platform.close()
        }
    }

    fun `test generation result tabs use native platform icons`() {
        val platform = FakePlatform()
        val client = HttpClient.newHttpClient()
        val scope = CoroutineScope(SupervisorJob())
        var view: RunResultView? = null
        try {
            platform.generationStatus = "SUCCESS"
            val sessions = SessionService(client, { null }, {})
            sessions.login(platform.origin, "ada@example.com", "secret")
            val run = GenerationRun(GenerationApi(PlatformHttp(client, sessions, "binding")), "p1", "generation-1")
            runInEdtAndWait {
                view = RunResultView("Payments", run, scope, null, {}, {}, artifactProject = project).also { it.start() }
            }

            val ready = AtomicBoolean()
            PlatformTestUtil.waitWithEventsDispatching("generation tabs were not rendered", {
                runInEdtAndWait {
                    val tabs = tabbedPane(checkNotNull(view))
                    ready.set(tabs?.indexOfTab("Artifacts")?.let { it >= 0 } == true)
                }
                ready.get()
            }, 5)

            runInEdtAndWait {
                val tabs = checkNotNull(tabbedPane(checkNotNull(view)))
                assertSame(AllIcons.Nodes.Console, tabs.getIconAt(tabs.indexOfTab("Log")))
                assertSame(AllIcons.General.Error, tabs.getIconAt(tabs.indexOfTab("Errors")))
                assertSame(AllIcons.Actions.Preview, tabs.getIconAt(tabs.indexOfTab("Preview")))
                assertSame(AllIcons.Nodes.Artifact, tabs.getIconAt(tabs.indexOfTab("Artifacts")))
            }
        } finally {
            view?.let { runInEdtAndWait(it::dispose) }
            scope.cancel()
            client.shutdownNow()
            platform.close()
        }
    }

    fun `test multiple preview samples share one selectable tab`() {
        val platform = FakePlatform()
        val client = HttpClient.newHttpClient()
        val scope = CoroutineScope(SupervisorJob())
        var view: RunResultView? = null
        try {
            platform.generationStatus = "SUCCESS"
            platform.generationPreview =
                """{"preview":[{"extension":"json","name":"customers","code":[{"id":"1"}]},{"extension":"json","name":"orders","code":[{"id":"2"}]}]}"""
            val sessions = SessionService(client, { null }, {})
            sessions.login(platform.origin, "ada@example.com", "secret")
            val run = GenerationRun(GenerationApi(PlatformHttp(client, sessions, "binding")), "p1", "generation-1")
            runInEdtAndWait {
                view = RunResultView("Payments", run, scope, null, {}, {}).also { it.start() }
            }

            val ready = AtomicBoolean()
            PlatformTestUtil.waitWithEventsDispatching("preview selector was not rendered", {
                runInEdtAndWait { ready.set(comboBox(checkNotNull(view))?.itemCount == 2) }
                ready.get()
            }, 5)

            runInEdtAndWait {
                val tabs = checkNotNull(tabbedPane(checkNotNull(view)))
                assertEquals(1, (0 until tabs.tabCount).count { tabs.getTitleAt(it) == "Preview" })
                assertEquals(listOf("customers", "orders"), (0 until 2).map { checkNotNull(comboBox(checkNotNull(view))).getItemAt(it) })
            }
        } finally {
            view?.let { runInEdtAndWait(it::dispose) }
            scope.cancel()
            client.shutdownNow()
            platform.close()
        }
    }

    fun `test history failure replaces the loading message in both panes`() {
        val platform = FakePlatform()
        val scope = CoroutineScope(SupervisorJob())
        val service = DatamimicPlatform.getInstance()
        var view: GenerationTasksView? = null
        try {
            PlatformTestUtil.waitWithEventsDispatching("platform state stayed unknown", { service.state.value != AuthState.Unknown }, 5)
            platform.generationHistoryStatus = 422
            platform.generationHistoryResponse = """{
                "detail":"Request validation failed",
                "code":"VALIDATION_ERROR",
                "errors":[{"loc":["body","filters","future_filter"],"msg":"Extra inputs are not permitted"}]
            }"""
            service.signIn(LoginInput(platform.origin, "ada@example.com", "secret", false))
            runInEdtAndWait {
                view = GenerationTasksView(project, scope).also {
                    it.show(FolderIdentity(platform.origin, "p1", "Payments"))
                }
            }

            val ready = AtomicBoolean()
            PlatformTestUtil.waitWithEventsDispatching("history error was not shown", {
                runInEdtAndWait {
                    val messages = labels(checkNotNull(view)).map(JLabel::getText)
                    ready.set(messages.count { it.startsWith("Tasks unavailable: Request validation failed") } == 2)
                }
                ready.get()
            }, 5)

            runInEdtAndWait {
                val messages = labels(checkNotNull(view)).map(JLabel::getText)
                assertEquals(2, messages.count { it.contains("filters.future_filter: Extra inputs are not permitted") })
                assertTrue(messages.none { it == "Loading tasks…" })
            }
        } finally {
            view?.let { runInEdtAndWait(it::dispose) }
            runCatching(service::signOut)
            scope.cancel()
            platform.close()
        }
    }

    fun `test the task list shows the comment as a column and the editor saves into its row`() {
        val platform = FakePlatform()
        val scope = CoroutineScope(SupervisorJob())
        val service = DatamimicPlatform.getInstance()
        var view: GenerationTasksView? = null
        try {
            PlatformTestUtil.waitWithEventsDispatching("platform state stayed unknown", { service.state.value != AuthState.Unknown }, 5)
            platform.generationStatus = "SUCCESS"
            platform.generationHistoryResponse = """{
                "data":[{"task_id":"generation-1","status":"SUCCESS","name":"GENERATE","date_queued":"2026-11-08T10:00:00Z",
                         "comment":"Nightly baseline\nsecond line","comment_updated_by":"bob@example.com","comment_updated_at":"2026-11-07T09:00:00"},
                        {"task_id":"t2","status":"SUCCESS","name":"GENERATE","comment":"<html><b>bold</b> hidden"}],
                "meta":{"pagination":{"current_page":1,"total_pages":1}}
            }"""
            service.signIn(LoginInput(platform.origin, "ada@example.com", "secret", false))
            val identity = FolderIdentity(platform.origin, "p1", "Payments")
            runInEdtAndWait {
                view = GenerationTasksView(project, scope).also { it.show(identity, "generation-1") }
            }

            PlatformTestUtil.waitWithEventsDispatching("the comment editor was not bound to the task", {
                find<TaskCommentPanel>(checkNotNull(view))?.area?.text == "Nightly baseline\nsecond line"
            }, 5)
            runInEdtAndWait {
                val list = checkNotNull(find<javax.swing.JList<*>>(checkNotNull(view)))
                @Suppress("UNCHECKED_CAST")
                val typed = list as javax.swing.JList<com.rapiddweller.datamimic.core.generation.GenerationTask>
                fun cellAt(index: Int) = typed.cellRenderer.getListCellRendererComponent(typed, typed.model.getElementAt(index), index, false, false)
                val cell = cellAt(0)
                // WHY: the list cell shows the first line only. The tooltip holds the whole comment.
                assertTrue(labels(cell).any { it.text == "Nightly baseline" })
                assertTrue((cell as javax.swing.JComponent).toolTipText.contains("second line"))
                assertTrue(checkNotNull(find<TaskCommentPanel>(checkNotNull(view))).info.text.startsWith("Last edited by bob@example.com on "))

                // WHY: other project members write comments. A text that starts with <html> must show as text, not render.
                val label = labels(cellAt(1)).single { it.text == "<html><b>bold</b> hidden" }
                assertEquals(true, label.getClientProperty("html.disable"))
            }

            runInEdtAndWait {
                val panel = checkNotNull(find<TaskCommentPanel>(checkNotNull(view)))
                panel.area.text = "  Release candidate  "
                panel.saveButton.doClick()
            }
            PlatformTestUtil.waitWithEventsDispatching("the saved comment did not reach the list row", {
                val list = find<javax.swing.JList<*>>(checkNotNull(view))
                (list?.model?.getElementAt(0) as? com.rapiddweller.datamimic.core.generation.GenerationTask)?.comment?.text == "Release candidate"
            }, 5)

            assertEquals(listOf("""PUT /api/v2/projects/p1/tasks/generation-1/comment {"comment":"Release candidate"}"""), platform.taskCommentRequests)
            runInEdtAndWait {
                val panel = checkNotNull(find<TaskCommentPanel>(checkNotNull(view)))
                assertEquals("Release candidate", panel.area.text)
                assertFalse(panel.saveButton.isEnabled)
                assertTrue(panel.info.text.startsWith("Last edited by ada@example.com on "))
            }
        } finally {
            view?.let { runInEdtAndWait(it::dispose) }
            runCatching(service::signOut)
            scope.cancel()
            platform.close()
        }
    }

    fun `test a load that was in flight during a Save does not bring the old comment back`() {
        val platform = FakePlatform()
        val scope = CoroutineScope(SupervisorJob())
        val service = DatamimicPlatform.getInstance()
        var view: GenerationTasksView? = null
        try {
            PlatformTestUtil.waitWithEventsDispatching("platform state stayed unknown", { service.state.value != AuthState.Unknown }, 5)
            platform.generationStatus = "SUCCESS"
            platform.historyFromComment = true
            platform.taskComment = "old"
            platform.taskCommentUpdatedBy = "bob@example.com"
            platform.taskCommentUpdatedAt = "2026-11-07T09:00:00"
            service.signIn(LoginInput(platform.origin, "ada@example.com", "secret", false))
            runInEdtAndWait {
                view = GenerationTasksView(project, scope).also { it.show(FolderIdentity(platform.origin, "p1", "Payments"), "generation-1") }
            }
            PlatformTestUtil.waitWithEventsDispatching("the editor did not show the comment", { find<TaskCommentPanel>(checkNotNull(view))?.area?.text == "old" }, 5)

            // WHY: the view reloads the list by itself when the task shows as finished. Wait until that is over.
            var reads = -1
            while (reads != platform.generationHistoryReads) {
                reads = platform.generationHistoryReads
                repeat(8) {
                    PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                    Thread.sleep(50)
                }
            }

            // One more load starts and holds the old comment. The user saves while it waits.
            val gate = CountDownLatch(1)
            platform.historyGate = gate
            runInEdtAndWait { buttons(checkNotNull(view)).single { it.text == "Refresh" }.doClick() }
            PlatformTestUtil.waitWithEventsDispatching("the extra load did not start", { platform.generationHistoryReads == reads + 1 }, 5)
            runInEdtAndWait {
                val panel = checkNotNull(find<TaskCommentPanel>(checkNotNull(view)))
                panel.area.text = "new"
                panel.saveButton.doClick()
            }
            PlatformTestUtil.waitWithEventsDispatching("the platform did not get the comment", { platform.taskComment == "new" }, 5)
            PlatformTestUtil.waitWithEventsDispatching("the saved comment did not reach the list row", {
                rowComment(checkNotNull(view)) == "new"
            }, 5)
            gate.countDown()
            repeat(20) {
                PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
                Thread.sleep(50)
            }

            assertEquals("new", rowComment(checkNotNull(view)))
            assertEquals("new", checkNotNull(find<TaskCommentPanel>(checkNotNull(view))).area.text)
        } finally {
            platform.historyGate?.countDown()
            view?.let { runInEdtAndWait(it::dispose) }
            runCatching(service::signOut)
            scope.cancel()
            platform.close()
        }
    }

    private fun rowComment(view: Component): String? =
        (find<javax.swing.JList<*>>(view)?.model?.getElementAt(0) as? com.rapiddweller.datamimic.core.generation.GenerationTask)?.comment?.text

    private fun buttons(component: Component): List<javax.swing.JButton> = when (component) {
        is javax.swing.JButton -> listOf(component)
        is Container -> component.components.flatMap(::buttons)
        else -> emptyList()
    }

    private inline fun <reified T : Component> find(component: Component): T? = find(component, T::class.java)

    private fun <T : Component> find(component: Component, type: Class<T>): T? = when {
        type.isInstance(component) -> type.cast(component)
        component is Container -> component.components.firstNotNullOfOrNull { find(it, type) }
        else -> null
    }

    private fun lines(count: Int) = (1..count).joinToString("\n") { "line $it" }

    private fun tabbedPane(component: Component): JBTabbedPane? = when (component) {
        is JBTabbedPane -> component
        is Container -> component.components.firstNotNullOfOrNull(::tabbedPane)
        else -> null
    }

    private fun textArea(component: Component): JBTextArea? = when (component) {
        is JBTextArea -> component
        is Container -> component.components.firstNotNullOfOrNull(::textArea)
        else -> null
    }

    private fun comboBox(component: Component): JComboBox<*>? = when (component) {
        is JComboBox<*> -> component
        is Container -> component.components.firstNotNullOfOrNull(::comboBox)
        else -> null
    }

    private fun labels(component: Component): List<JLabel> = when (component) {
        is JLabel -> listOf(component)
        is Container -> component.components.flatMap(::labels)
        else -> emptyList()
    }
}
