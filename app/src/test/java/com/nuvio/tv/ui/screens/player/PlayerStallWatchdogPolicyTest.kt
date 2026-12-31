package com.nuvio.tv.ui.screens.player

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerStallWatchdogPolicyTest {

    @Test
    fun `resets timer while backgrounded even past stall threshold`() {
        val decision = PlayerStallWatchdogPolicy.evaluate(
            PlayerStallWatchdogPolicy.Input(
                bufferedPositionMs = 45_000L,
                playheadMs = 5_000L,
                durationMs = 120_000L,
                stalledForMs = 30_000L,
                isInBackground = true,
            ),
        )
        assertEquals(PlayerStallWatchdogPolicy.Decision.ResetTimer, decision)
    }

    @Test
    fun `keeps waiting below stall threshold in foreground`() {
        val decision = PlayerStallWatchdogPolicy.evaluate(
            PlayerStallWatchdogPolicy.Input(
                bufferedPositionMs = 45_000L,
                playheadMs = 5_000L,
                durationMs = 120_000L,
                stalledForMs = PlayerRuntimeController.STALL_WATCHDOG_THRESHOLD_MS - 1L,
                isInBackground = false,
            ),
        )
        assertEquals(PlayerStallWatchdogPolicy.Decision.KeepWaiting, decision)
    }

    @Test
    fun `seeks past buffered edge when stalled in foreground`() {
        val decision = PlayerStallWatchdogPolicy.evaluate(
            PlayerStallWatchdogPolicy.Input(
                bufferedPositionMs = 45_000L,
                playheadMs = 5_000L,
                durationMs = 120_000L,
                stalledForMs = PlayerRuntimeController.STALL_WATCHDOG_THRESHOLD_MS,
                isInBackground = false,
            ),
        )
        assertEquals(
            PlayerStallWatchdogPolicy.Decision.SeekPastBufferedEdge(45_250L),
            decision,
        )
    }

    @Test
    fun `audio that goes in and never comes out is not a stuck download`() {
        assertTrue(audioNotDecoding(ahead = 37_000L, buffersIn = 130, buffersOut = 0))
        // It plays, or it has only just begun.
        assertFalse(audioNotDecoding(ahead = 37_000L, buffersIn = 130, buffersOut = 1))
        assertFalse(audioNotDecoding(ahead = 37_000L, buffersIn = 24, buffersOut = 0))
        // Little downloaded: the wait is for the network.
        assertFalse(audioNotDecoding(ahead = 4_999L, buffersIn = 130, buffersOut = 0))
        // A video without audio, or with the sound turned off.
        assertFalse(audioNotDecoding(ahead = 37_000L, buffersIn = 0, buffersOut = 0))
    }

    private fun audioNotDecoding(ahead: Long, buffersIn: Int, buffersOut: Int) =
        PlayerStallWatchdogPolicy.isAudioNotDecoding(
            bufferedPositionMs = 1_000L + ahead,
            playheadMs = 1_000L,
            audioBuffersIn = buffersIn,
            audioBuffersOut = buffersOut
        )

    @Test
    fun `clamps seek target to duration minus one and skips invalid durations or non-ahead buffers`() {
        assertEquals(
            PlayerStallWatchdogPolicy.Decision.SeekPastBufferedEdge(119_999L),
            PlayerStallWatchdogPolicy.evaluate(
                PlayerStallWatchdogPolicy.Input(
                    bufferedPositionMs = 119_900L,
                    playheadMs = 5_000L,
                    durationMs = 120_000L,
                    stalledForMs = 20_000L,
                    isInBackground = false,
                ),
            ),
        )
        assertEquals(
            PlayerStallWatchdogPolicy.Decision.SkipUnknownDuration,
            PlayerStallWatchdogPolicy.evaluate(
                PlayerStallWatchdogPolicy.Input(
                    bufferedPositionMs = 45_000L,
                    playheadMs = 5_000L,
                    durationMs = C.TIME_UNSET,
                    stalledForMs = 20_000L,
                    isInBackground = false,
                ),
            ),
        )
        assertEquals(
            PlayerStallWatchdogPolicy.Decision.SkipBufferedNotAhead,
            PlayerStallWatchdogPolicy.evaluate(
                PlayerStallWatchdogPolicy.Input(
                    bufferedPositionMs = 5_000L,
                    playheadMs = 5_000L,
                    durationMs = 120_000L,
                    stalledForMs = 20_000L,
                    isInBackground = false,
                ),
            ),
        )
    }
}
