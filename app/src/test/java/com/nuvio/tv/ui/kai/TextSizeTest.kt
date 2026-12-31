package com.nuvio.tv.ui.kai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSizeTest {
    @Test
    fun `normal keeps the size of the TV, up to what fits`() {
        assertEquals(1f, KaiAppearance.textScale(1f, KaiTextSize.NORMAL), 0.001f)
        assertEquals(1.15f, KaiAppearance.textScale(1.5f, KaiTextSize.NORMAL), 0.001f)
    }

    @Test
    fun `each size is bigger than the one before and none leaves the screen`() {
        val scales = KaiTextSize.entries.map { KaiAppearance.textScale(1f, it) }
        assertEquals(scales.sorted(), scales)
        assertEquals(scales.size, scales.toSet().size)
        assertTrue(KaiTextSize.entries.all { KaiAppearance.textScale(2f, it) <= 1.3f })
    }

    @Test
    fun `pressing OK goes round all the sizes`() {
        assertEquals(KaiTextSize.BIG, KaiTextSize.NORMAL.next())
        assertEquals(KaiTextSize.SMALL, KaiTextSize.BIGGER.next())
    }
}
