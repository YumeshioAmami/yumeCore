package com.yume.core

import kotlin.test.Test
import kotlin.test.assertEquals

class VersionTest {
    @Test
    fun version() {
        assertEquals("0.2.1", YUME_CORE_VERSION)
    }
}
