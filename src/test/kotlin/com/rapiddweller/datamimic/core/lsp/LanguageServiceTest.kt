// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.lsp

import com.rapiddweller.datamimic.core.PlatformErrorCode
import com.rapiddweller.datamimic.core.PlatformException
import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.project.ProjectState
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.reflect.KClass

/** Each transition of the `LanguageState` diagram in issue #87, and the cases that the diagram maps to its states. */
class LanguageServiceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val platform = FakeLanguagePlatform()
    private val projectState = MutableStateFlow(ProjectState.Inactive)
    private val identity = FolderIdentity(PlatformOrigin("https://platform.example"), "p1", "Shop")
    private val service = LanguageService(identity, platform, scope, waitsMs = listOf(10L), enableChecks = 3, enableCheckIntervalMs = 10)

    init {
        // WHY: the test reads the state at its own pace; this keeps every state that the service published.
        scope.launch { service.state.collect { platform.states += it } }
    }

    @After
    fun tearDown() {
        service.close()
        scope.cancel()
    }

    @Test
    fun `Disconnected to Connecting to Ready when the project becomes active`() {
        assertIs(LanguageState.Disconnected::class)
        val init = CompletableDeferred<Unit>()
        platform.initGate = init
        service.follow(projectState)

        projectState.value = ProjectState.Active
        await(LanguageState.Connecting::class)
        init.complete(Unit)
        val ready = await(LanguageState.Ready::class) as LanguageState.Ready

        assertEquals(platform.bridges.single().port, ready.endpoint.port)
        assertEquals("datamimic://project/p1", ready.endpoint.rootUri)
        assertTrue(ready.endpoint.initializationOptions().contains(platform.bridges.single().secret))
    }

    @Test
    fun `an inactive project tells why there is no connection`() {
        service.follow(projectState)

        assertTrue(state().detail!!.contains("Sign in to https://platform.example"))
        projectState.value = ProjectState.Suspended
        awaitUntil { state().detail == "The session expired. Sign in again." }
        assertTrue(platform.inits.isEmpty())
    }

    @Test
    fun `Connecting to Disabled when the server is off on the platform, and the IDE announces it`() {
        platform.initFailure = PlatformException(404, PlatformErrorCode.LSP_DISABLED, "off")
        activate()

        val disabled = await(LanguageState.Disabled::class) as LanguageState.Disabled

        assertTrue(disabled.announce)
        assertTrue(platform.bridges.isEmpty())
    }

    @Test
    fun `Connecting to Rejected when the platform refuses the access, without a new try`() {
        platform.initFailure = PlatformException(403, PlatformErrorCode.UNKNOWN, "Access denied")
        activate()

        assertEquals("Access denied", await(LanguageState.Rejected::class).detail)
        Thread.sleep(100)
        assertEquals(1, platform.inits.size)
    }

    @Test
    fun `Connecting to Reconnecting when the platform cannot be reached, then Ready after the retry`() {
        platform.initFailure = IOException("no route")
        activate()

        await(LanguageState.Reconnecting::class)
        platform.initFailure = null

        await(LanguageState.Ready::class)
        assertTrue(platform.inits.size >= 2)
    }

    @Test
    fun `Ready to Connected when the link opens`() {
        activate()
        val ready = await(LanguageState.Ready::class) as LanguageState.Ready

        platform.bridges.single().link(LspLink.OPEN)

        val connected = await(LanguageState.Connected::class) as LanguageState.Connected
        assertSame(ready.endpoint, connected.endpoint)
    }

    @Test
    fun `Connected to Reconnecting when the link is lost, then Connecting and Ready with a new bridge`() {
        val first = connected()

        first.link(LspLink.CLOSED)

        awaitUntil { platform.bridges.size == 2 && state() is LanguageState.Ready }
        assertTrue(first.closed)
        assertNotSame(first, platform.bridges.last())
        assertTrue(platform.states.any { it is LanguageState.Reconnecting })
    }

    @Test
    fun `a late callback of an old bridge changes nothing`() {
        val first = connected()
        first.link(LspLink.CLOSED)
        awaitUntil { platform.bridges.size == 2 && state() is LanguageState.Ready }

        first.link(LspLink.OPEN)
        first.reject()
        Thread.sleep(100)

        assertIs(LanguageState.Ready::class)
    }

    @Test
    fun `Connected to Rejected when the platform refuses the bridge, and no retry follows`() {
        val bridge = connected()

        bridge.reject()

        await(LanguageState.Rejected::class)
        assertTrue(bridge.closed)
        Thread.sleep(100)
        assertEquals(1, platform.bridges.size)
    }

    @Test
    fun `Rejected to Ready when the user asks again`() {
        platform.initFailure = PlatformException(403, PlatformErrorCode.UNKNOWN, "Access denied")
        activate()
        await(LanguageState.Rejected::class)
        platform.initFailure = null

        runBlocking { service.reconnect() }

        assertIs(LanguageState.Ready::class)
    }

    @Test
    fun `Disabled to Connecting to Ready when the user turns the server on`() {
        platform.initFailure = PlatformException(404, PlatformErrorCode.LSP_DISABLED, "off")
        activate()
        await(LanguageState.Disabled::class)
        platform.initFailure = null

        runBlocking { service.setEnabled(true) }

        assertEquals(listOf(true), platform.settings)
        assertIs(LanguageState.Ready::class)
        assertTrue(platform.states.any { it is LanguageState.Connecting && it.detail == "Waiting for the platform to report it on." })
    }

    @Test
    fun `a turn on that the platform does not report in time ends Disabled with a hint and no announcement`() {
        platform.initFailure = PlatformException(404, PlatformErrorCode.LSP_DISABLED, "off")
        activate()
        await(LanguageState.Disabled::class)

        runBlocking { service.setEnabled(true) }

        val disabled = state() as LanguageState.Disabled
        assertFalse(disabled.announce)
        assertTrue(disabled.detail!!.startsWith("Turned on, but"))
        assertEquals(4, platform.inits.size)
    }

    @Test
    fun `Ready to Disabled when the user turns the server off`() {
        activate()
        await(LanguageState.Ready::class)

        runBlocking { service.setEnabled(false) }

        assertEquals("Turned off for Shop.", (state() as LanguageState.Disabled).detail)
        assertTrue(platform.bridges.single().closed)
    }

    @Test
    fun `Connected to Disabled when the user turns the server off`() {
        val bridge = connected()

        runBlocking { service.setEnabled(false) }

        assertIs(LanguageState.Disabled::class)
        assertTrue(bridge.closed)
    }

    @Test
    fun `a failed setting change keeps the state and reports the error to the caller`() {
        val bridge = connected()
        val before = state()
        platform.settingFailure = IOException("offline")

        assertThrows(IOException::class.java) { runBlocking { service.setEnabled(false) } }

        assertSame(before, state())
        assertFalse(bridge.closed)
    }

    @Test
    fun `Connected to Disconnected when the project becomes inactive`() {
        val bridge = connected()

        projectState.value = ProjectState.Suspended

        await(LanguageState.Disconnected::class)
        assertTrue(bridge.closed)
    }

    @Test
    fun `Ready to Disconnected when the project becomes inactive, and a retry does not connect again`() {
        activate()
        await(LanguageState.Ready::class)
        platform.bridges.single().link(LspLink.CLOSED)

        projectState.value = ProjectState.Closing

        await(LanguageState.Disconnected::class)
        Thread.sleep(100)
        assertIs(LanguageState.Disconnected::class)
        assertTrue(platform.bridges.all { it.closed })
    }

    @Test
    fun `a project that becomes active again connects again`() {
        connected()
        projectState.value = ProjectState.Suspended
        await(LanguageState.Disconnected::class)

        projectState.value = ProjectState.Active

        await(LanguageState.Ready::class)
        assertEquals(2, platform.bridges.size)
    }

    private fun activate() {
        service.follow(projectState)
        projectState.value = ProjectState.Active
    }

    private fun connected(): FakeBridge {
        activate()
        await(LanguageState.Ready::class)
        val bridge = platform.bridges.last()
        bridge.link(LspLink.OPEN)
        await(LanguageState.Connected::class)
        return bridge
    }

    private fun state(): LanguageState = service.state.value

    private fun assertIs(type: KClass<out LanguageState>) = assertTrue("state is ${state()}", type.isInstance(state()))

    private fun await(type: KClass<out LanguageState>): LanguageState {
        awaitUntil { type.isInstance(state()) }
        return state()
    }

    private fun awaitUntil(condition: () -> Boolean) = runBlocking {
        withTimeout(5_000) { while (!condition()) delay(5) }
    }

    private class FakeBridge(override val port: Int, private val onRejected: () -> Unit, private val onLink: (LspLink) -> Unit) : LanguageBridge {
        override val secret: String = "secret-$port"

        @Volatile
        var closed = false

        fun link(link: LspLink) = onLink(link)

        fun reject() = onRejected()

        override fun close() {
            closed = true
        }
    }

    private class FakeLanguagePlatform : LanguagePlatform {
        val inits = CopyOnWriteArrayList<String>()
        val settings = CopyOnWriteArrayList<Boolean>()
        val bridges = CopyOnWriteArrayList<FakeBridge>()
        val states = LinkedBlockingQueue<LanguageState>()

        @Volatile
        var initFailure: Exception? = null

        @Volatile
        var settingFailure: Exception? = null

        @Volatile
        var initGate: CompletableDeferred<Unit>? = null

        override fun init(projectId: String): LspInit {
            inits += projectId
            initGate?.let { gate -> runBlocking { withTimeout(5_000) { gate.await() } } }
            initFailure?.let { throw it }
            return LspInit(DocumentUris.root(projectId), JsonObject(emptyMap()))
        }

        override fun setEnabled(projectId: String, enabled: Boolean) {
            settingFailure?.let { throw it }
            settings += enabled
        }

        override fun openBridge(projectId: String, onRejected: () -> Unit, onLink: (LspLink) -> Unit, log: (String) -> Unit): LanguageBridge =
            FakeBridge(1000 + bridges.size, onRejected, onLink).also { bridges += it }
    }
}
