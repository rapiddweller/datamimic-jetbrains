// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide.generation

import com.intellij.execution.RunManager
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.util.JDOMUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.FakePlatform
import com.rapiddweller.datamimic.core.PlatformHttp
import com.rapiddweller.datamimic.core.SessionService
import com.rapiddweller.datamimic.core.generation.GenerationApi
import com.rapiddweller.datamimic.core.generation.GenerationRun
import com.rapiddweller.datamimic.core.generation.StopState
import com.rapiddweller.datamimic.core.generation.TaskType
import com.rapiddweller.datamimic.core.generation.TaskStatus
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.ide.platformTargetError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jdom.Element
import java.net.http.HttpClient
import javax.swing.JLabel

class NativeGenerationRunConfigurationTest : BasePlatformTestCase() {
    private var fakePlatform: FakePlatform? = null

    override fun tearDown() {
        try {
            fakePlatform?.close()
        } finally {
            super.tearDown()
        }
    }

    fun `test explicit open creates exactly one local configuration with the standard task type`() {
        val identity = FolderIdentity(PlatformOrigin.parse("https://platform.example"), "new", "Payments")
        RunManager.getInstance(project).selectedConfiguration = null

        ensureNativeRunConfiguration(project, identity)
        ensureNativeRunConfiguration(project, identity)

        val type = ConfigurationTypeUtil.findConfigurationType(DatamimicRunConfigurationType::class.java)
        val settings = RunManager.getInstance(project).getConfigurationSettingsList(type)
            .filter { (it.configuration as? DatamimicRunConfiguration)?.projectId == identity.projectId }
        assertEquals(1, settings.size)
        assertTrue(settings.single().isStoredInLocalWorkspace)
        assertSame(settings.single(), RunManager.getInstance(project).selectedConfiguration)
        assertEquals(TaskType.STANDARD, (settings.single().configuration as DatamimicRunConfiguration).taskType)
    }

    fun `test existing matching configurations keep their storage task type and selection`() {
        val identity = FolderIdentity(PlatformOrigin.parse("https://platform.example"), "existing", "Payments")
        val type = ConfigurationTypeUtil.findConfigurationType(DatamimicRunConfigurationType::class.java)
        val manager = RunManager.getInstance(project)
        val first = configuration(manager, type, identity, TaskType.INFINITE, "Infinite").also {
            manager.addConfiguration(it)
            it.storeInDotIdeaFolder()
        }
        val second = configuration(manager, type, identity, TaskType.TIMED_5_MIN, "Timed").also(manager::addConfiguration)
        manager.selectedConfiguration = second

        ensureNativeRunConfiguration(project, identity)

        val configurations = manager.getConfigurationSettingsList(type).filter {
            (it.configuration as? DatamimicRunConfiguration)?.projectId == identity.projectId
        }
        assertEquals(listOf(TaskType.INFINITE, TaskType.TIMED_5_MIN), configurations.map { (it.configuration as DatamimicRunConfiguration).taskType })
        assertFalse(first.isStoredInLocalWorkspace)
        assertSame(second, manager.selectedConfiguration)
    }

    fun `test creating configuration preserves an unrelated selection`() {
        val type = ConfigurationTypeUtil.findConfigurationType(DatamimicRunConfigurationType::class.java)
        val manager = RunManager.getInstance(project)
        val selected = configuration(
            manager,
            type,
            FolderIdentity(PlatformOrigin.parse("https://platform.example"), "other", "Other"),
            TaskType.STANDARD,
        ).also(manager::addConfiguration)
        manager.selectedConfiguration = selected

        ensureNativeRunConfiguration(
            project,
            FolderIdentity(PlatformOrigin.parse("https://platform.example"), "new", "Payments"),
        )

        assertSame(selected, manager.selectedConfiguration)
    }

    fun `test configuration persists only identity and task type`() {
        val type = ConfigurationTypeUtil.findConfigurationType(DatamimicRunConfigurationType::class.java)
        val source = type.createTemplateConfiguration(project) as DatamimicRunConfiguration
        source.origin = "https://platform.example"
        source.projectId = "p1"
        source.taskType = TaskType.INFINITE
        val xml = Element("configuration")
        source.writeExternal(xml)

        val restored = type.createTemplateConfiguration(project) as DatamimicRunConfiguration
        restored.readExternal(xml)

        assertEquals("https://platform.example", restored.origin)
        assertEquals("p1", restored.projectId)
        assertEquals(TaskType.INFINITE, restored.taskType)
        assertFalse(JDOMUtil.writeElement(xml).contains("token", ignoreCase = true))
    }

    fun `test target validation rejects stale identity and origin`() {
        val expected = FolderIdentity(PlatformOrigin.parse("https://one.example"), "p1", "Payments")
        assertEquals(
            "This window has another DATAMIMIC project open.",
            platformTargetError(expected, expected.copy(projectId = "p2"), expected.origin, null),
        )
        assertEquals(
            "Sign in to https://one.example first.",
            platformTargetError(expected, expected, PlatformOrigin.parse("https://two.example"), null),
        )
        assertEquals(
            "DATAMIMIC is not connected to this project.",
            platformTargetError(expected, expected, expected.origin, null),
        )
    }

    fun `test handler uses terminal status and sends one cancellation`() {
        val run = generationRun()
        val handler = ServerGenerationProcessHandler({}, {}, ::runNow)
        handler.startNotify()
        handler.started(run)
        handler.destroyProcess()
        handler.destroyProcess()
        assertEquals(1, platform().cancelRequests)
        assertEquals(StopState.REQUESTED, run.stopState)
        assertFalse(handler.isProcessTerminated)
        handler.completed(TaskStatus.CANCELLED)
        assertEquals(1, handler.exitCode)

        val success = ServerGenerationProcessHandler({}, {}, ::runNow)
        success.startNotify()
        success.started(generationRun())
        success.completed(TaskStatus.SUCCESS_WITH_WARNING)
        assertEquals(0, success.exitCode)
    }

    fun `test a stop before the run exists is sent when the run starts`() {
        val handler = ServerGenerationProcessHandler({}, {}, ::runNow)
        handler.startNotify()
        handler.destroyProcess()
        assertFalse(handler.accepting())
        assertEquals(0, platform().cancelRequests)

        val run = generationRun()
        handler.started(run)

        assertEquals(1, platform().cancelRequests)
        assertEquals(StopState.REQUESTED, run.stopState)
    }

    fun `test failed cancellation can retry while duplicate successful stops are deduplicated`() {
        var failures = 0
        val run = generationRun()
        platform().failingGenerationCancels = 1
        val handler = ServerGenerationProcessHandler({}, { failures++ }, ::runNow)
        handler.startNotify()
        handler.started(run)

        handler.requestStop()
        assertEquals(1, platform().cancelRequests)
        assertEquals(1, failures)
        assertEquals(StopState.NOT_REQUESTED, run.stopState)
        handler.requestStop()
        handler.requestStop()
        assertEquals(2, platform().cancelRequests)
        assertEquals(StopState.REQUESTED, run.stopState)
    }

    fun `test detach and console close never cancel`() {
        var detached = 0
        val handler = ServerGenerationProcessHandler({ detached++ }, {}, ::runNow)
        handler.startNotify()
        handler.started(generationRun())
        handler.detachProcess()
        assertEquals(1, detached)
        assertEquals(0, platform().cancelRequests)

        val scope = CoroutineScope(SupervisorJob())
        lateinit var console: NativeGenerationConsole
        val consoleHandler = ServerGenerationProcessHandler({ console.detach() }, {}, ::runNow)
        console = NativeGenerationConsole(project, "Payments", scope, consoleHandler)
        consoleHandler.startNotify()
        consoleHandler.started(generationRun())
        console.dispose()
        assertEquals(0, platform().cancelRequests)
        scope.cancel()
    }

    fun `test console close detaches after failed native stop`() {
        lateinit var console: NativeGenerationConsole
        val scope = CoroutineScope(SupervisorJob())
        platform().failingGenerationCancels = 1
        val handler = ServerGenerationProcessHandler({ console.detach() }, {}, ::runNow)
        console = NativeGenerationConsole(project, "Payments", scope, handler)
        handler.startNotify()
        handler.started(generationRun())
        handler.destroyProcess()
        console.dispose()

        assertEquals(1, platform().cancelRequests)
        assertTrue(handler.isProcessTerminated)
        scope.cancel()
    }

    fun `test console tells when the generation did not start`() {
        val scope = CoroutineScope(SupervisorJob())
        val handler = ServerGenerationProcessHandler({}, {}, ::runNow)
        val console = NativeGenerationConsole(project, "Payments", scope, handler)
        handler.startNotify()

        handler.rejected()
        console.notStarted()

        assertEquals("The Payments generation did not start.", console.components.filterIsInstance<JLabel>().single().text)
        assertTrue(handler.isProcessTerminated)
        assertEquals(0, platform().cancelRequests)
        console.dispose()
        scope.cancel()
    }

    fun `test a detached console refuses a run and leaves closing it to the caller`() {
        val scope = CoroutineScope(SupervisorJob())
        lateinit var console: NativeGenerationConsole
        val handler = ServerGenerationProcessHandler({ console.detach() }, {}, ::runNow)
        console = NativeGenerationConsole(project, "Payments", scope, handler)
        handler.startNotify()
        handler.detachProcess()
        assertTrue(handler.observationDetached)

        val run = generationRun()
        assertFalse(console.attach(run))
        console.notStarted()

        assertEquals("Starting Payments generation…", console.components.filterIsInstance<JLabel>().single().text)
        assertTrue("the console did not close the run it refused", run.share())
        run.close()
        run.close()
        assertFalse("the caller's close is the last one", run.share())
        scope.cancel()
    }

    fun `test closing the console twice detaches the handler once`() {
        var detachedViews = 0
        lateinit var console: NativeGenerationConsole
        val scope = CoroutineScope(SupervisorJob())
        val handler = ServerGenerationProcessHandler({ detachedViews++; console.detach() }, {}, ::runNow)
        console = NativeGenerationConsole(project, "Payments", scope, handler)
        handler.startNotify()

        console.dispose()
        console.dispose()

        assertTrue(handler.observationDetached)
        assertEquals(1, detachedViews)
        assertEquals(0, platform().cancelRequests)
        scope.cancel()
    }

    private fun runNow(call: () -> Unit) = call()

    private fun platform(): FakePlatform = fakePlatform ?: FakePlatform().also { fakePlatform = it }

    private fun configuration(
        manager: RunManager,
        type: DatamimicRunConfigurationType,
        identity: FolderIdentity,
        taskType: TaskType,
        suffix: String = "",
    ) = manager.createConfiguration("DATAMIMIC: ${identity.projectName} $suffix".trim(), type).apply {
        (configuration as DatamimicRunConfiguration).apply {
            origin = identity.origin.value
            projectId = identity.projectId
            this.taskType = taskType
        }
    }

    private fun generationRun(): GenerationRun {
        val platform = platform()
        val stored = arrayOfNulls<String>(1)
        val sessions = SessionService(HttpClient.newHttpClient(), { stored[0] }, { stored[0] = it })
        sessions.login(platform.origin, "ada@example.com", "secret")
        return GenerationRun(GenerationApi(PlatformHttp(HttpClient.newHttpClient(), sessions, "binding")), "p1", "generation-1")
    }
}
