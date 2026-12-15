// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.workspace

/** One file whose state in the local folder is not the same as on the platform. */
sealed interface SyncIssue {
    val path: String

    /** The file changed here and on the platform. The user must select the version to keep. */
    data class Conflict(override val path: String) : SyncIssue

    /** The platform did not confirm the last saved content yet: the upload waits to start, runs or failed. */
    data class UnconfirmedUpload(override val path: String) : SyncIssue

    /** The file is not in the folder, but it is on the platform. The user decides to restore it or to delete it there. */
    data class MissingLocally(override val path: String) : SyncIssue

    /**
     * The platform has the file, but this computer cannot store it: its name clashes with another name in a different
     * case, or it is not a valid file name here. This is not a local change.
     */
    data class NotSyncable(override val path: String) : SyncIssue

    /** The last sync step of the file failed. */
    data class Failed(override val path: String, val message: String) : SyncIssue
}

/** The line that tells the user about [this] issue. */
internal fun SyncIssue.text(): String = if (this is SyncIssue.Failed) "$path: $message" else path

/** The result of one full sync pass. */
sealed interface SyncResult {
    /**
     * The pass ran to the end, and the platform has the local state of every file.
     *
     * It does not mean that every platform change is in the local folder. A file with unsaved edits in an editor keeps
     * its local version until a later pass.
     */
    data object Completed : SyncResult

    /** The pass ran to the end, but [issues] are not the same here and on the platform. */
    data class CompletedWithIssues(val issues: List<SyncIssue>) : SyncResult {
        init {
            require(issues.isNotEmpty()) { "A result with issues must name at least one issue." }
        }
    }

    /** The pass or the uploads after it did not end. The sync state is not known. */
    data class NotFinished(val reason: Reason) : SyncResult

    enum class Reason {
        /** The time limit of the caller ended first. */
        TIMEOUT,

        /** The workspace session closed. */
        CANCELLED,
    }
}
