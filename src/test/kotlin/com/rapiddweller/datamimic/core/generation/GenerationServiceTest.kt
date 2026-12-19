// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.generation

import com.rapiddweller.datamimic.core.FakePlatform
import com.rapiddweller.datamimic.core.PlatformErrorCode
import com.rapiddweller.datamimic.core.PlatformException
import com.rapiddweller.datamimic.core.PlatformHttp
import com.rapiddweller.datamimic.core.SessionService
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.LocksApi
import com.rapiddweller.datamimic.core.workspace.NoEditor
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import com.rapiddweller.datamimic.core.workspace.SyncIssue
import com.rapiddweller.datamimic.core.workspace.SyncResult
import com.rapiddweller.datamimic.core.workspace.WorkspaceApi
import com.rapiddweller.datamimic.core.workspace.WorkspaceSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.net.http.HttpClient
import kotlin.time.Duration

class GenerationServiceTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val platform = FakePlatform()
    private val http = HttpClient.newHttpClient()
    private var stored: String? = null
    private val sessions = SessionService(http, { stored }, { stored = it })
    private val transport = PlatformHttp(http, sessions, "binding-1")
    private val identity = FolderIdentity(platform.origin, "p1", "Demo")

    /** The value that the IDE gives as the signed-in session. The thread of the fake platform can change it. */
    @Volatile
    private var session: Any? = "session-1"
    private val service = GenerationService(GenerationApi(transport), now = { 100 }) { session }

    private val conflict = SyncIssue.Conflict("model/a.xml")
    private val upload = SyncIssue.UnconfirmedUpload("model/b.xml")
    private val missing = SyncIssue.MissingLocally("model/c.xml")
    private val failed = SyncIssue.Failed("model/d.xml", "disk full")
    private val notSyncable = SyncIssue.NotSyncable("model/E.xml")

    @Before
    fun signIn() {
        sessions.login(platform.origin, "ada@example.com", "secret")
    }

    @After
    fun tearDown() = platform.close()

    /** Gives [result] for each sync pass, and [issues] as the unsynced files. */
    private class FakeFiles(var result: () -> SyncResult, var issues: List<SyncIssue> = emptyList()) : GenerationFiles {
        var timeout: Duration? = null
        var syncs = 0

        override suspend fun syncNow(timeout: Duration): SyncResult {
            this.timeout = timeout
            syncs++
            return result()
        }

        override fun unsyncedFiles() = issues
    }

    private fun files(result: SyncResult) = FakeFiles({ result }, (result as? SyncResult.CompletedWithIssues)?.issues.orEmpty())

    private fun prepare(files: GenerationFiles) = runBlocking { service.prepare(identity, files) }

    private fun start(preparation: GenerationPreparation, confirmed: Boolean = false) =
        runBlocking { service.start(preparation, TaskType.STANDARD, confirmed) }

    @Test
    fun `a completed sync is ready and starts one platform task`() {
        val files = files(SyncResult.Completed)
        val preparation = prepare(files)

        assertEquals(GenerationReadiness.Ready, preparation.readiness)
        assertEquals(GenerationService.SYNC_TIMEOUT, files.timeout)
        val start = start(preparation) as GenerationStart.Started
        assertEquals("generation-1", start.run.taskId)
        assertEquals("p1", start.run.projectId)
        assertEquals(1, platform.generationRequests.size)
    }

    @Test
    fun `every local issue requires a confirmation`() {
        val issues = listOf(conflict, upload, missing, failed)
        val preparation = prepare(files(SyncResult.CompletedWithIssues(issues)))

        assertEquals(GenerationReadiness.RequiresConfirmation(issues), preparation.readiness)
        assertThrows(IllegalArgumentException::class.java) { start(preparation, confirmed = false) }
        assertTrue(platform.generationRequests.isEmpty())
    }

    @Test
    fun `a confirmed preparation starts the run`() {
        val preparation = prepare(files(SyncResult.CompletedWithIssues(listOf(conflict))))

        assertTrue(start(preparation, confirmed = true) is GenerationStart.Started)
        assertEquals(1, platform.generationRequests.size)
    }

    @Test
    fun `a file that this computer cannot store does not change the readiness`() {
        assertEquals(GenerationReadiness.Ready, prepare(files(SyncResult.CompletedWithIssues(listOf(notSyncable)))).readiness)
        assertEquals(
            GenerationReadiness.RequiresConfirmation(listOf(conflict)),
            prepare(files(SyncResult.CompletedWithIssues(listOf(notSyncable, conflict)))).readiness,
        )
    }

    @Test
    fun `a sync that did not finish blocks the run`() {
        for (reason in SyncResult.Reason.entries) {
            val preparation = prepare(files(SyncResult.NotFinished(reason)))

            assertThrows(IllegalArgumentException::class.java) { start(preparation, confirmed = true) }
        }
        assertEquals(GenerationReadiness.Blocked(BlockReason.SYNC_TIMEOUT, "60"), prepare(files(SyncResult.NotFinished(SyncResult.Reason.TIMEOUT))).readiness)
        assertEquals(GenerationReadiness.Blocked(BlockReason.SYNC_CANCELLED), prepare(files(SyncResult.NotFinished(SyncResult.Reason.CANCELLED))).readiness)
        assertTrue(platform.generationRequests.isEmpty())
    }

    @Test
    fun `an unreachable platform blocks the run with the error message`() {
        val preparation = prepare(FakeFiles({ throw IOException("Connection refused") }))

        assertEquals(GenerationReadiness.Blocked(BlockReason.SYNC_FAILED, "Connection refused"), preparation.readiness)
        assertThrows(IllegalArgumentException::class.java) { start(preparation, confirmed = true) }
        assertTrue(platform.generationRequests.isEmpty())
    }

    @Test
    fun `a platform error keeps its error code, and another error has none`() {
        val refused = prepare(FakeFiles({ throw PlatformException(409, PlatformErrorCode.CONFLICT, "Busy") })).readiness
        val local = prepare(FakeFiles({ throw IOException("disk full") })).readiness

        assertEquals(GenerationReadiness.Blocked(BlockReason.SYNC_FAILED, "Busy", PlatformErrorCode.CONFLICT), refused)
        assertEquals(GenerationReadiness.Blocked(BlockReason.SYNC_FAILED, "disk full", null), local)
    }

    @Test
    fun `a network error tells the user that the platform cannot be reached`() {
        val offline = prepare(FakeFiles({ throw ConnectException() })).readiness as GenerationReadiness.Blocked

        assertEquals(BlockReason.SYNC_FAILED, offline.reason)
        assertEquals("The platform cannot be reached. Check the network connection, then try again.", offline.detail)
        assertEquals(generationErrorText(UnknownHostException("platform")), generationErrorText(ConnectException()))
        // WHY: a local file error is also an IOException, but the network is not the cause.
        assertEquals("model/a.xml", generationErrorText(AccessDeniedException("model/a.xml")))
        assertEquals("ConnectionClosed", generationErrorText(IllegalStateException("ConnectionClosed")))
    }

    @Test
    fun `cancellation goes to the caller`() {
        assertThrows(CancellationException::class.java) { prepare(FakeFiles({ throw CancellationException("closed") })) }
    }

    @Test
    fun `nobody signed in blocks the run without a sync`() {
        session = null
        val files = files(SyncResult.Completed)

        assertEquals(GenerationReadiness.Blocked(BlockReason.NOT_SIGNED_IN), prepare(files).readiness)
        assertEquals(0, files.syncs)
    }

    @Test
    fun `a new session makes the preparation stale`() {
        val preparation = prepare(files(SyncResult.Completed))
        session = "session-2"

        assertEquals(GenerationStart.Stale(StaleReason.SESSION_CHANGED), start(preparation))
        assertTrue(platform.generationRequests.isEmpty())
    }

    @Test
    fun `a new file issue makes the preparation stale`() {
        val files = files(SyncResult.CompletedWithIssues(listOf(conflict)))
        val preparation = prepare(files)
        files.issues = listOf(conflict, upload)

        assertEquals(GenerationStart.Stale(StaleReason.FILES_CHANGED), start(preparation, confirmed = true))
        assertTrue(platform.generationRequests.isEmpty())
    }

    @Test
    fun `a file change of a ready preparation makes it stale`() {
        val files = files(SyncResult.Completed)
        val preparation = prepare(files)
        files.issues = listOf(upload)

        assertEquals(GenerationStart.Stale(StaleReason.FILES_CHANGED), start(preparation))
    }

    @Test
    fun `fewer issues or a new file that this computer cannot store keep the preparation valid`() {
        val files = files(SyncResult.CompletedWithIssues(listOf(conflict, upload)))
        val preparation = prepare(files)
        files.issues = listOf(conflict, notSyncable)

        assertTrue(start(preparation, confirmed = true) is GenerationStart.Started)
    }

    @Test
    fun `a preparation starts one run only`() {
        val preparation = prepare(files(SyncResult.Completed))
        start(preparation)

        assertThrows(IllegalArgumentException::class.java) { start(preparation) }
        assertEquals(1, platform.generationRequests.size)
    }

    @Test
    fun `a session change during the dispatch closes the run but keeps the task`() {
        val preparation = prepare(files(SyncResult.Completed))
        platform.onGenerate = { session = "session-2" }

        assertSame(GenerationStart.SessionEnded, start(preparation))
        assertEquals(1, platform.generationRequests.size)
    }

    @Test
    fun `a refused dispatch goes to the caller and uses up the preparation`() {
        val preparation = prepare(files(SyncResult.Completed))
        platform.generationDispatchStatus = 409

        assertThrows(Exception::class.java) { start(preparation) }
        platform.generationDispatchStatus = 202
        assertThrows(IllegalArgumentException::class.java) { start(preparation) }
        assertEquals(1, platform.generationRequests.size)
    }

    @Test
    fun `prepare syncs a real workspace session`() {
        val scope = CoroutineScope(SupervisorJob())
        val workspace = WorkspaceSession(
            "p1", ProjectFolder(temp.newFolder("p1").toPath()), WorkspaceApi(transport), LocksApi(transport), http, sessions, "binding-1", scope, NoEditor,
        )
        try {
            val preparation = runBlocking { service.prepare(workspace, identity) }

            assertEquals(GenerationReadiness.Ready, preparation.readiness)
            assertTrue(start(preparation) is GenerationStart.Started)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { service.prepare(workspace, identity.copy(projectId = "p2")) }
            }
        } finally {
            workspace.beginShutdown(release = false)
            scope.cancel()
        }
    }
}
