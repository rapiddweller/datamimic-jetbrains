// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide.generation

import com.rapiddweller.datamimic.core.PlatformErrorCode
import com.rapiddweller.datamimic.core.generation.BlockReason
import com.rapiddweller.datamimic.core.generation.GenerationReadiness
import com.rapiddweller.datamimic.core.workspace.SyncIssue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationLauncherTest {
    @Test
    fun `the confirmation names each file with its issue`() {
        val text = confirmationText(
            listOf(
                SyncIssue.UnconfirmedUpload("b.xml"),
                SyncIssue.Conflict("a.xml"),
                SyncIssue.MissingLocally("c.xml"),
                SyncIssue.Failed("d.xml", "disk full"),
            ),
        )

        assertEquals(
            listOf(
                "a.xml: changed here and on the platform",
                "b.xml: the upload is not confirmed",
                "c.xml: deleted here, but still on the platform",
                "d.xml: the sync failed (disk full)",
            ),
            text.lines().drop(2),
        )
    }

    @Test
    fun `a long list names the first files and counts the others`() {
        val text = confirmationText((1..25).map { SyncIssue.Conflict("f%02d.xml".format(it)) })

        assertTrue(text.contains("f20.xml"))
        assertTrue(!text.contains("f21.xml"))
        assertTrue(text.endsWith("… and 5 more"))
    }

    @Test
    fun `each block reason has its own text and its own code`() {
        val texts = BlockReason.entries.map { blockedText(GenerationReadiness.Blocked(it, "offline")) }

        assertEquals(texts.size, texts.toSet().size)
        assertEquals(BlockReason.entries.size, BlockReason.entries.map { it.code }.toSet().size)
        assertTrue(blockedText(GenerationReadiness.Blocked(BlockReason.SYNC_FAILED, "offline")).endsWith("offline"))
        assertTrue(blockedText(GenerationReadiness.Blocked(BlockReason.SYNC_FAILED, "Busy", PlatformErrorCode.CONFLICT)).endsWith("Busy (CONFLICT)"))
        assertTrue(blockedText(GenerationReadiness.Blocked(BlockReason.SYNC_TIMEOUT, "60")).contains("did not finish in 60 s"))
    }
}
