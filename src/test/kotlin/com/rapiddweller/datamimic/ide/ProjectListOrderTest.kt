// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectListOrderTest {
    @Test
    fun `the opening project comes first, then downloaded, then not downloaded`() {
        val downloaded = setOf("open", "local")
        val ids = listOf("remote", "local", "open", "remote2")
        assertEquals(listOf("open", "local", "remote", "remote2"), ids.sortedBy { listPlace(it, "open", downloaded) })
    }

    @Test
    fun `an active project without a local copy stays with the not downloaded projects`() {
        assertEquals(2, listPlace("open", "open", emptySet()))
    }

    @Test
    fun `without an active project the downloaded projects come first`() {
        assertEquals(listOf("local", "remote"), listOf("remote", "local").sortedBy { listPlace(it, null, setOf("local")) })
    }
}
