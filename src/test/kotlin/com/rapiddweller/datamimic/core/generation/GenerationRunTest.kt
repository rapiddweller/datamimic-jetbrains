// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.generation

import com.rapiddweller.datamimic.core.FakePlatform
import com.rapiddweller.datamimic.core.PlatformHttp
import com.rapiddweller.datamimic.core.SessionService
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.http.HttpClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GenerationRunTest {
    private val platform = FakePlatform()
    private val http = HttpClient.newHttpClient()
    private var stored: String? = null
    private val sessions = SessionService(http, { stored }, { stored = it })
    private val api = GenerationApi(PlatformHttp(http, sessions, "binding"))

    @After
    fun tearDown() = platform.close()

    @Test
    fun `refresh observes status and stops reading a completed log`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        platform.generationLog = "started"
        val run = GenerationRun(api, "p1", "generation-1", startedAt = 100, now = { 2_100 })

        val running = run.refresh()
        assertEquals(TaskStatus.RUNNING, running.status)
        assertEquals("started", running.log)
        assertFalse(running.logCompleted)
        assertEquals(2_000, running.elapsedMillis)

        platform.generationLog = "finished"
        platform.generationLogCompleted = true
        val terminal = run.refresh()
        assertEquals("finished", terminal.log)
        assertTrue(terminal.logCompleted)
        val reads = platform.generationLogReads
        platform.generationLog = "must not replace completed log"
        run.refresh()
        assertEquals(reads, platform.generationLogReads)
    }

    @Test
    fun `elapsed includes dispatch wait and freezes at terminal status`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        var clock = 2_100L
        val run = GenerationRun(api, "p1", "generation-1", startedAt = 100, now = { clock })

        val running = run.refresh()
        assertEquals(2_000, running.elapsedMillis)

        platform.generationStatus = "SUCCESS"
        clock = 3_100
        val terminal = run.refresh()
        assertEquals(3_000, terminal.elapsedMillis)

        clock = 4_100
        assertEquals(3_000, run.refresh().elapsedMillis)
    }

    @Test
    fun `close only stops observation while stop requests platform cancellation`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        val run = GenerationRun(api, "p1", "generation-1")

        run.close()
        assertTrue(platform.cancelledGenerationTasks.isEmpty())
        run.stop()

        assertEquals(listOf("generation-1"), platform.cancelledGenerationTasks)
        assertEquals(TaskStatus.CANCELLED, GenerationRun(api, "p1", "generation-1").refresh().status)
    }

    @Test
    fun `bound generation recovers after same origin session replacement`() = runBlocking {
        platform.sessionId = "first"
        sessions.login(platform.origin, "ada@example.com", "secret")
        val run = GenerationRun(api.boundTo(platform.origin), "p1", "generation-1")

        platform.sessionId = "replacement"
        sessions.login(platform.origin, "ada@example.com", "secret")
        val snapshot = run.refresh()

        assertEquals(TaskStatus.RUNNING, snapshot.status)
        assertEquals(1, platform.generationStatusReads)
    }

    @Test
    fun `bound generation fails closed after session switches to another origin`() = runBlocking {
        val other = FakePlatform()
        try {
            sessions.login(platform.origin, "ada@example.com", "secret")
            val run = GenerationRun(api.boundTo(platform.origin), "p1", "generation-1")

            sessions.login(other.origin, "ada@example.com", "secret")
            val snapshot = run.refresh()

            assertNotNull(snapshot.statusError)
            assertEquals(0, platform.generationStatusReads)
            assertEquals(0, other.generationStatusReads)
        } finally {
            other.close()
        }
    }

    @Test
    fun `bound generation fails closed after logout`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        val run = GenerationRun(api.boundTo(platform.origin), "p1", "generation-1")

        sessions.logout()
        val snapshot = run.refresh()

        assertNotNull(snapshot.statusError)
        assertEquals(0, platform.generationStatusReads)
    }

    @Test
    fun `log and preview failures remain visible for retry`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        platform.generationStatus = "SUCCESS"
        platform.failingGenerationLogReads = 1
        platform.failingGenerationPreviewReads = 1
        val run = GenerationRun(api, "p1", "generation-1")

        val failed = run.refresh()
        assertEquals(TaskStatus.SUCCESS, failed.status)
        assertNotNull(failed.logError)
        assertNotNull(failed.previewError)
        val retried = run.refresh()

        assertEquals(TaskStatus.SUCCESS, retried.status)
        assertNull(retried.logError)
        assertNull(retried.previewError)
    }

    @Test
    fun `terminal task keeps refreshing an incomplete log`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        platform.generationStatus = "SUCCESS"
        platform.generationLogCompleted = false
        val run = GenerationRun(api, "p1", "generation-1")

        assertTrue(run.refresh().needsRefresh)
        assertTrue(run.refresh().needsRefresh)

        assertEquals(2, platform.generationLogReads)
    }

    @Test
    fun `newly dispatched task keeps polling until it becomes visible`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        platform.generationSearchResponse = """{"data":[]}"""
        assertTrue(GenerationRun(api, "p1", "generation-1").refresh().unavailable)

        val run = GenerationRun(api, "p1", "generation-1")
        run.awaitVisibility()

        assertTrue(run.refresh().needsRefresh)
        assertEquals(0, platform.generationLogReads)

        platform.generationSearchResponse = """{"data":[{"task_id":"generation-1","status":"QUEUED"}]}"""
        assertEquals(TaskStatus.QUEUED, run.refresh().status)
        assertEquals(3, platform.generationStatusReads)
    }

    @Test
    fun `each status read gives one observation kind`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        val run = GenerationRun(api, "p1", "generation-1")

        assertEquals(RunObservation.Observed(TaskStatus.RUNNING), run.refresh().observation)

        platform.generationStatus = "SOMETHING_NEW"
        val unknown = run.refresh()
        assertEquals(RunObservation.Unknown, unknown.observation)
        assertEquals(TaskStatus.UNKNOWN, unknown.status)
        assertTrue(unknown.active)

        platform.generationSearchResponse = "{"
        val failed = run.refresh().observation
        assertTrue("observation: $failed", failed is RunObservation.ObservationFailed && failed.last == RunObservation.Unknown)

        platform.generationSearchResponse = """{"data":[]}"""
        val gone = run.refresh()
        assertEquals(RunObservation.Unavailable, gone.observation)
        assertTrue(gone.unavailable)
        assertFalse(gone.needsRefresh)
    }

    @Test
    fun `a failed status read keeps the last status and does not stop log reads`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        val run = GenerationRun(api, "p1", "generation-1")
        run.refresh()
        val logReads = platform.generationLogReads

        platform.generationSearchResponse = "{"
        val failed = run.refresh()

        assertTrue(failed.observation is RunObservation.ObservationFailed)
        assertNotNull(failed.statusError)
        assertEquals(TaskStatus.RUNNING, failed.status)
        assertTrue(failed.needsRefresh)
        assertEquals(logReads + 1, platform.generationLogReads)
    }

    @Test
    fun `a dispatched task that is not listed yet stays awaiting, also after a failed read`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        platform.generationSearchResponse = """{"data":[]}"""
        val run = GenerationRun(api, "p1", "generation-1")
        run.awaitVisibility()

        assertEquals(RunObservation.AwaitingVisibility, run.refresh().observation)
        platform.generationSearchResponse = "{"
        val failed = run.refresh()
        assertEquals(RunObservation.AwaitingVisibility, (failed.observation as RunObservation.ObservationFailed).last)
        assertTrue(failed.active)
        platform.generationSearchResponse = """{"data":[]}"""
        assertEquals(RunObservation.AwaitingVisibility, run.refresh().observation)
    }

    @Test
    fun `a stop is requested once and confirmed by the terminal status`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        val run = GenerationRun(api, "p1", "generation-1")
        assertEquals(StopState.NOT_REQUESTED, run.stopState)

        assertTrue(run.stop())
        assertEquals(StopState.REQUESTED, run.stopState)
        assertFalse("a second stop sends no call", run.stop())
        assertEquals(1, platform.cancelRequests)

        run.refresh()
        assertEquals(StopState.CONFIRMED, run.stopState)
        assertFalse(run.stop())
        assertEquals(1, platform.cancelRequests)
    }

    @Test
    fun `a failed stop returns to not requested and can be sent again`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        platform.failingGenerationCancels = 1
        val run = GenerationRun(api, "p1", "generation-1")

        assertThrows(Exception::class.java) { run.stop() }
        assertEquals(StopState.NOT_REQUESTED, run.stopState)
        assertEquals(TaskStatus.RUNNING, run.refresh().status)
        assertEquals(StopState.NOT_REQUESTED, run.stopState)

        assertTrue(run.stop())
        assertEquals(2, platform.cancelRequests)
        assertEquals(StopState.REQUESTED, run.stopState)
    }

    @Test
    fun `a stop in flight blocks a second stop call`() {
        runBlocking { sessions.login(platform.origin, "ada@example.com", "secret") }
        val gate = CountDownLatch(1)
        platform.cancelGate = gate
        val run = GenerationRun(api, "p1", "generation-1")
        val first = Executors.newSingleThreadExecutor()
        try {
            val sent = first.submit<Boolean> { run.stop() }
            while (platform.cancelRequests == 0) Thread.sleep(10)

            assertFalse(run.stop())
            gate.countDown()
            assertTrue(sent.get(5, TimeUnit.SECONDS))
            assertEquals(1, platform.cancelRequests)
        } finally {
            gate.countDown()
            first.shutdownNow()
        }
    }

    @Test
    fun `two runs of one task share one stop request`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        val console = GenerationRun(api, "p1", "generation-1")
        val reselected = GenerationRun(api.boundTo(platform.origin), "p1", "generation-1")

        assertTrue(console.stop())

        assertEquals(StopState.REQUESTED, reselected.stopState)
        assertFalse("the second view sends no call", reselected.stop())
        assertEquals(1, platform.cancelRequests)
        reselected.refresh()
        assertEquals(StopState.CONFIRMED, console.stopState)
    }

    @Test
    fun `a task that is not queued or running is never sent a stop call`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        for (status in listOf("FINALIZING", "RETRY", "SUCCESS", "CANCELLED", "SOMETHING_NEW")) {
            platform.generationStatus = status
            val run = GenerationRun(GenerationApi(PlatformHttp(http, sessions, "binding")), "p1", "generation-1")

            assertThrows(status, TaskNotStoppableException::class.java) { run.stop() }
            assertEquals(status, StopState.NOT_REQUESTED, run.stopState)
            assertFalse(status, run.refresh().stoppable)
        }
        assertEquals(0, platform.cancelRequests)
    }

    @Test
    fun `the status is read again just before the stop call`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        val run = GenerationRun(api, "p1", "generation-1")
        assertTrue(run.refresh().stoppable)

        platform.generationStatus = "FINALIZING"

        assertThrows(TaskNotStoppableException::class.java) { run.stop() }
        assertEquals(0, platform.cancelRequests)
    }

    @Test
    fun `a stop of a dispatched task waits until it is listed as queued`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        platform.generationSearchResponse = """{"data":[]}"""
        var pauses = 0
        val run = GenerationRun(api, "p1", "generation-1", pause = {
            if (++pauses == 2) platform.generationSearchResponse = """{"data":[{"task_id":"generation-1","status":"QUEUED"}]}"""
        })
        run.awaitVisibility()
        assertTrue("Stop is offered while the task is not listed yet", run.refresh().stoppable)

        assertTrue(run.stop())

        assertEquals(2, pauses)
        assertEquals(1, platform.cancelRequests)
    }

    @Test
    fun `a dispatched task that is listed as finished is not stopped`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        platform.generationSearchResponse = """{"data":[]}"""
        val run = GenerationRun(api, "p1", "generation-1", pause = {
            platform.generationSearchResponse = """{"data":[{"task_id":"generation-1","status":"SUCCESS"}]}"""
        })
        run.awaitVisibility()

        val refused = assertThrows(TaskNotStoppableException::class.java) { run.stop() }

        assertEquals(TaskStatus.SUCCESS, refused.status)
        assertEquals(0, platform.cancelRequests)
        assertEquals(StopState.NOT_REQUESTED, run.stopState)
    }

    @Test
    fun `a task that is never listed is not stopped`() = runBlocking {
        sessions.login(platform.origin, "ada@example.com", "secret")
        platform.generationSearchResponse = """{"data":[]}"""
        var waited = 0L
        val dispatched = GenerationRun(api, "p1", "generation-1", pause = { waited += it }).apply { awaitVisibility() }
        val old = GenerationRun(GenerationApi(PlatformHttp(http, sessions, "binding")), "p1", "generation-1", pause = { fail("an old task is not waited for") })

        val refused = assertThrows(TaskNotStoppableException::class.java) { dispatched.stop() }
        assertThrows(TaskNotStoppableException::class.java) { old.stop() }

        assertNull(refused.status)
        assertEquals(GenerationRun.VISIBILITY_WAIT_MS, waited)
        assertEquals(0, platform.cancelRequests)
    }
}
