// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.project

import kotlinx.coroutines.Deferred

/** Keeps a closing session visible until its own shutdown completion says it is safe to replace. */
internal class WorkspaceRegistry<T> {
    internal class Entry<T>(
        val value: T,
        val claim: AutoCloseable? = null,
        var shutdown: Deferred<Unit>? = null,
        var finalization: Deferred<Unit>? = null,
    )

    private val entries = mutableMapOf<String, Entry<T>>()
    private var admitting = true
    private var disposed = false

    @Synchronized
    fun getOrCreate(projectId: String, claim: (() -> AutoCloseable)? = null, create: () -> T): T {
        check(admitting) { "DATAMIMIC is shutting down." }
        val entry = entries[projectId]
        check(entry?.shutdown == null) { "Workspace session is closing." }
        if (entry != null) return entry.value
        val heldClaim = claim?.invoke()
        return try {
            create().also { entries[projectId] = Entry(it, heldClaim) }
        } catch (e: Throwable) {
            runCatching { heldClaim?.close() }
            throw e
        }
    }

    @Synchronized
    fun closeAdmission() {
        admitting = false
    }

    @Synchronized
    fun reopenAdmission() {
        if (!disposed) admitting = true
    }

    @Synchronized
    fun closeAdmissionPermanently() {
        disposed = true
        admitting = false
    }

    @Synchronized
    fun beginShutdown(projectId: String, begin: (T) -> Deferred<Unit>, finalize: (Entry<T>) -> Deferred<Unit>): Entry<T>? = entries[projectId]?.also { entry ->
        if (entry.shutdown == null) entry.shutdown = begin(entry.value)
        if (entry.finalization == null) entry.finalization = finalize(entry)
    }

    @Synchronized
    fun projectIds(): List<String> = entries.keys.toList()

    @Synchronized
    fun value(projectId: String): T? = entries[projectId]?.value

    @Synchronized
    fun shutdown(projectId: String): Deferred<Unit>? = entries[projectId]?.finalization

    @Synchronized
    fun values(): List<T> = entries.values.map(Entry<T>::value)

    @Synchronized
    fun remove(projectId: String, entry: Entry<T>): Boolean {
        if (entries[projectId] != entry) return false
        entry.claim?.close()
        return entries.remove(projectId, entry)
    }
}
