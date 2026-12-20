package com.isygold.vitamincleaner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProgressTest {

    @Test
    fun calculatesClampedPercentage() {
        assertEquals(0, progressPercent(0, 100))
        assertEquals(42, progressPercent(42, 100))
        assertEquals(100, progressPercent(100, 100))
        assertEquals(100, progressPercent(150, 100))
        assertEquals(0, progressPercent(-5, 100))
        assertEquals(33, progressPercent(1, 3))
    }

    @Test
    fun returnsNullWithoutUsableTotal() {
        assertNull(progressPercent(10, null))
        assertNull(progressPercent(10, 0))
        assertNull(progressPercent(10, -1))
    }
}
