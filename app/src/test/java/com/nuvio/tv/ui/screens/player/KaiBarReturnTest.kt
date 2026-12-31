package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Closing a menu of the player leaves the user on the button that opened it. */
class KaiBarReturnTest {

    private val open = PlayerUiState(showControls = true)

    @Test
    fun `every menu goes back to its own button`() {
        assertEquals(KaiBarButton.EPISODES, open.copy(showEpisodesPanel = true).openedFromBarButton())
        assertEquals(KaiBarButton.AUDIO, open.copy(showAudioOverlay = true).openedFromBarButton())
        assertEquals(KaiBarButton.SUBTITLES, open.copy(showSubtitleOverlay = true).openedFromBarButton())
        // The look of the subtitles is opened from their menu.
        assertEquals(KaiBarButton.SUBTITLES, open.copy(showSubtitleStylePanel = true).openedFromBarButton())
    }

    @Test
    fun `what the three dots hold goes back to them`() {
        listOf(
            open.copy(showSourcesPanel = true),
            open.copy(showChaptersPanel = true),
            open.copy(showPartyPanel = true),
            open.copy(showSpeedDialog = true),
            open.copy(showDiscTitlesDialog = true)
        ).forEach { assertEquals(KaiBarButton.MORE, it.openedFromBarButton()) }
    }

    @Test
    fun `with nothing open there is nowhere to go back to`() {
        assertNull(open.openedFromBarButton())
        assertNull(PlayerUiState(showControls = false).openedFromBarButton())
    }

    @Test
    fun `each button has its own place`() {
        val focus = KaiBarFocus(more = androidx.compose.ui.focus.FocusRequester())
        assertEquals(4, KaiBarButton.entries.map(focus::of).toSet().size)
        assertSame(focus.more, focus.of(KaiBarButton.MORE))
    }
}
