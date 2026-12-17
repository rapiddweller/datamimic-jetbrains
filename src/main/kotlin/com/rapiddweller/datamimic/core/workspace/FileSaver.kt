// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.workspace

import com.rapiddweller.datamimic.core.PlatformErrorCode
import com.rapiddweller.datamimic.core.PlatformException
import com.rapiddweller.datamimic.core.SessionExpiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import java.io.IOException

enum class UploadFailure {
    /** Someone changed the file on the platform after this IDE read it, or created it there first. */
    CONCURRENT_CHANGE,

    /** Another client holds or took over the edit lock. */
    LOCK_LOST,
    SESSION_ENDED,
    OTHER,
}

sealed interface UploadState {
    data object Synced : UploadState

    data object Uploading : UploadState

    data class Failed(val failure: UploadFailure, val message: String) : UploadState
}

/**
 * Uploads saved content of one platform project: an update against the file's base version under its edit lease, or a
 * create for a file the platform does not have yet. The newest bytes stay here until the platform confirmed them; a
 * failed upload keeps them for retry, never drops them silently.
 */
internal class FileSaver(
    private val projectId: String,
    private val api: WorkspaceApi,
    private val locks: LockService,
    private val bases: FileBases,
    private val refreshedEtag: (path: String) -> String?,
    private val scope: CoroutineScope,
    private val onStateChanged: (path: String) -> Unit,
    private val onIdle: (path: String) -> Unit,
    private val accepting: () -> Boolean = { true },
) {
    private val records = mutableMapOf<String, UploadRecord>()

    @Synchronized
    fun state(path: String): UploadState = records[path]?.state ?: UploadState.Synced

    @Synchronized
    fun unconfirmedPaths(): Set<String> = records.filterValues { it.pending != null }.keys

    /** Releasing the lease now would let another client write before this IDE knows the version it is based on. */
    @Synchronized
    fun needsLease(path: String): Boolean = records[path]?.needsLease == true

    @Synchronized
    fun isUploading(): Boolean = records.values.any { it.running }

    @Synchronized
    fun isUploading(path: String): Boolean = records[path]?.running == true

    fun save(path: String, bytes: ByteArray) {
        if (!accepting()) return
        synchronized(this) { record(path).pending = bytes }
        upload(path)
    }

    fun retry(path: String) = upload(path)

    /** Uploads again only files whose failed upload may succeed after the stream comes back. */
    fun retryTransientFailures() {
        if (!accepting()) return
        val failed = synchronized(this) {
            records.values.filter { it.running }.forEach { it.retryRequested = true }
            records.filterValues { it.failure?.retryable == true }.keys.toList()
        }
        failed.forEach(::upload)
    }

    /**
     * The editor no longer needs the file while the version of its last upload is still unknown. Stops waiting for it,
     * so the lease can be given back; the next save then fails visibly and asks for a reload instead of guessing.
     */
    @Synchronized
    fun stopWaitingForVersion(path: String) {
        val record = records[path] ?: return
        if (!record.running && record.pending == null) {
            record.acceptedHash = null
            forgetIfSynced(path)
        }
    }

    /** Forgets the upload state of [path]; its local file stays and is compared with the platform again. */
    fun discard(path: String) {
        synchronized(this) {
            // WHY: an upload in flight could still land after the re-read and silently replace the reloaded version.
            check(records[path]?.running != true) { "The file is still being saved to the platform. Try again in a moment." }
            records.remove(path)
        }
        onStateChanged(path)
        onIdle(path)
    }

    private fun upload(path: String) {
        if (!accepting()) return
        synchronized(this) {
            val record = record(path)
            if (record.running) return
            record.running = true
            record.failure = null
        }
        onStateChanged(path)
        scope.launch(Dispatchers.IO) {
            var failed = false
            var recover = false
            var retryable = false
            try {
                while (true) {
                    if (synchronized(this@FileSaver) { records.getValue(path).acceptedHash != null }) adoptUploadedVersion(path)
                    val bytes = synchronized(this@FileSaver) { records.getValue(path).pending } ?: break
                    put(path, bytes)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                val failure = e.failure()
                retryable = e.isRetryable()
                val message = failureMessage(path, e)
                synchronized(this@FileSaver) { records.getValue(path).failure = RecordedFailure(UploadState.Failed(failure, message), retryable) }
                if (failure == UploadFailure.LOCK_LOST) locks.drop(path)
                onStateChanged(path)
            } finally {
                // WHY: decided together with leaving the running phase, so a save that arrived after the loop's last check is not stranded.
                val again = synchronized(this@FileSaver) {
                    val record = records.getValue(path)
                    record.running = false
                    recover = failed && retryable && record.retryRequested
                    record.retryRequested = false
                    val pendingAgain = !failed && record.pending != null
                    forgetIfSynced(path)
                    pendingAgain
                }
                onStateChanged(path)
                if ((recover || again) && isActive) upload(path) else if (!needsLease(path)) onIdle(path)
            }
        }
    }

    private suspend fun put(path: String, bytes: ByteArray) {
        val ref = DocumentRef(projectId, path)
        // WHY: without a base the platform has no version of this file that this IDE knows, so it may only create it.
        val base = bases.get(path)
        if (base == null) api.create(ref, bytes) else api.update(ref, bytes, base.etag, locks.lease(path).generation)
        synchronized(this) {
            val record = records.getValue(path)
            // WHY: identity, not equality: a newer save that arrived during the upload must still be uploaded.
            if (record.pending === bytes) record.pending = null
            record.acceptedHash = sha256(bytes)
        }
        // WHY: the old base names a version that no longer exists; a crash now leaves no base, and the next sync compares contents.
        bases.remove(path)
        adoptUploadedVersion(path)
    }

    private suspend fun adoptUploadedVersion(path: String) {
        val next = readVersion(path) ?: throw IllegalStateException("The platform listed no version for $path after saving.")
        synchronized(this) {
            val record = records.getValue(path)
            record.acceptedHash?.let { bases.set(path, FileBase(next, it)) }
            record.acceptedHash = null
        }
    }

    /** The upload response carries no ETag; while the lease is held, the refreshed tree shows this upload's version. */
    private suspend fun readVersion(path: String): String? {
        for (pause in VERSION_READ_RETRY_DELAYS_MS) {
            try {
                return refreshedEtag(path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                delay(pause)
            }
        }
        return refreshedEtag(path)
    }

    private fun failureMessage(path: String, error: Exception): String {
        val detail = error.message ?: error.javaClass.simpleName
        val saved = synchronized(this) { records[path]?.let { it.acceptedHash != null && it.pending == null } == true }
        return if (saved) "Saved, but the platform's new version could not be read ($detail). Retry to continue editing." else detail
    }

    private fun record(path: String): UploadRecord = records.getOrPut(path, ::UploadRecord)

    /** Drops the record of [path] when it holds nothing, so that only files with upload work keep one. */
    private fun forgetIfSynced(path: String) {
        if (records[path]?.synced == true) records.remove(path)
    }

    private companion object {
        val VERSION_READ_RETRY_DELAYS_MS = listOf(250L, 1_000L)
    }

    private fun Exception.isRetryable(): Boolean =
        this is SessionExpiredException || this is IOException || (this is PlatformException && status >= 500)

    private fun Exception.failure(): UploadFailure = when {
        this is SessionExpiredException -> UploadFailure.SESSION_ENDED
        this is PlatformException && (code == PlatformErrorCode.FILE_ETAG_MISMATCH || code == PlatformErrorCode.CONFLICT) -> UploadFailure.CONCURRENT_CHANGE
        this is PlatformException && isLockLoss() -> UploadFailure.LOCK_LOST
        else -> UploadFailure.OTHER
    }
}

/**
 * The upload state of one file. A file without a record is synced. Read and change it only while holding the lock of
 * its [FileSaver].
 */
private class UploadRecord {
    /** The newest saved bytes that the platform has not confirmed yet. */
    var pending: ByteArray? = null

    /** SHA-256 of bytes that the platform accepted, while the version they produced is not read yet. */
    var acceptedHash: String? = null

    /** An upload coroutine owns this file. */
    var running = false

    /** The last upload failed; cleared when the next upload starts. */
    var failure: RecordedFailure? = null

    /** A live recovery asked for another try while the upload ran; only set while [running]. */
    var retryRequested = false

    val state: UploadState get() = failure?.state ?: if (running) UploadState.Uploading else UploadState.Synced

    val needsLease: Boolean get() = pending != null || acceptedHash != null

    val synced: Boolean get() = !needsLease && !running && failure == null
}

private class RecordedFailure(val state: UploadState.Failed, val retryable: Boolean)
