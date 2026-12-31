package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonSubtitleAttachTest {
    @Test
    fun `an automatic pick waits only when it would reload a playing video`() {
        assertFalse(addonSubtitleAttachIsSeamless(usingMpv = false, playing = true, needsReload = true))
        assertTrue(addonSubtitleAttachIsSeamless(usingMpv = false, playing = true, needsReload = false))
        assertTrue(addonSubtitleAttachIsSeamless(usingMpv = false, playing = false, needsReload = true))
        assertTrue(addonSubtitleAttachIsSeamless(usingMpv = true, playing = true, needsReload = true))
    }
}
