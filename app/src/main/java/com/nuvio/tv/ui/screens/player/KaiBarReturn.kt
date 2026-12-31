package com.nuvio.tv.ui.screens.player

import androidx.compose.ui.focus.FocusRequester

/** The buttons of the player's bar that open something. */
internal enum class KaiBarButton { EPISODES, SUBTITLES, AUDIO, MORE }

/**
 * The button what is open now belongs to, or null when nothing is. Closing it leaves the user there, not on play.
 * What the three dots hold goes back to the three dots.
 */
internal fun PlayerUiState.openedFromBarButton(): KaiBarButton? = when {
    showEpisodesPanel -> KaiBarButton.EPISODES
    showAudioOverlay -> KaiBarButton.AUDIO
    showSubtitleOverlay || showSubtitleStylePanel || showSubtitleTimingDialog -> KaiBarButton.SUBTITLES
    showSourcesPanel || showChaptersPanel || showPartyPanel || showSpeedDialog || showDiscTitlesDialog ||
        showSubtitleDelayOverlay -> KaiBarButton.MORE
    else -> null
}

internal class KaiBarFocus(val more: FocusRequester) {
    val episodes = FocusRequester()
    val subtitles = FocusRequester()
    val audio = FocusRequester()

    fun of(button: KaiBarButton): FocusRequester = when (button) {
        KaiBarButton.EPISODES -> episodes
        KaiBarButton.SUBTITLES -> subtitles
        KaiBarButton.AUDIO -> audio
        KaiBarButton.MORE -> more
    }
}
