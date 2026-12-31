package com.nuvio.tv.core.player

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.Allocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Adapted from chrisk325/NuvioTV (GPL-3.0). */
@UnstableApi
class StorageRamLoadControlTest {

    private class FakeDelegate(var continueLoading: Boolean = true) : LoadControl {
        var startPlayback = true
        override fun getAllocator(): Allocator = throw UnsupportedOperationException()
        override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean = continueLoading
        override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean = startPlayback
        override fun getBackBufferDurationUs(playerId: PlayerId): Long = 7L
    }

    private fun params(bufferedMs: Long, rebuffering: Boolean = false) = LoadControl.Parameters(
        PlayerId.UNSET,
        Timeline.EMPTY,
        MediaSource.MediaPeriodId(Any()),
        /* playbackPositionUs= */ 0L,
        /* bufferedDurationUs= */ bufferedMs * 1000L,
        /* playbackSpeed= */ 1f,
        /* playWhenReady= */ true,
        rebuffering,
        /* targetLiveOffsetUs= */ C.TIME_UNSET,
        /* lastRebufferRealtimeMs= */ C.TIME_UNSET
    )

    @Test
    fun `without storage everything is the delegate's decision`() {
        val delegate = FakeDelegate()
        val control = StorageRamLoadControl(delegate, storageRamLimitUs = { -1L }, nowMs = { 0L })
        assertTrue(control.shouldContinueLoading(params(bufferedMs = 60_000)))
        delegate.continueLoading = false
        assertFalse(control.shouldContinueLoading(params(bufferedMs = 1_000)))
        assertTrue(control.shouldStartPlayback(params(bufferedMs = 0)))
        assertEquals(7L, control.getBackBufferDurationUs(PlayerId.UNSET))
    }

    @Test
    fun `stops at the memory limit while storage holds the rest`() {
        val full = mutableListOf<Boolean>()
        val control = StorageRamLoadControl(FakeDelegate(), { 10_000_000L }, onRamFull = { full += it }, nowMs = { 0L })
        assertTrue(control.shouldContinueLoading(params(bufferedMs = 9_999)))
        assertFalse(control.shouldContinueLoading(params(bufferedMs = 10_000)))
        assertEquals(listOf(false, true), full)
    }

    @Test
    fun `the memory limit goes away when storage drops out`() {
        var limitUs = 10_000_000L
        val control = StorageRamLoadControl(FakeDelegate(), { limitUs }, nowMs = { 0L })
        assertFalse(control.shouldContinueLoading(params(bufferedMs = 12_000)))
        limitUs = -1L
        assertTrue(control.shouldContinueLoading(params(bufferedMs = 12_000)))
    }

    @Test
    fun `a refill longer than the memory limit can still be met`() {
        var now = 1_000L
        val delegate = FakeDelegate().apply { startPlayback = false }
        val control = StorageRamLoadControl(delegate, { 10_000_000L }, nowMs = { now })
        control.shouldStartPlayback(params(bufferedMs = 12_000, rebuffering = true))
        assertTrue(control.shouldContinueLoading(params(bufferedMs = 12_000, rebuffering = true)))
        // Playing again: the limit is back.
        delegate.startPlayback = true
        control.shouldStartPlayback(params(bufferedMs = 30_000, rebuffering = true))
        assertFalse(control.shouldContinueLoading(params(bufferedMs = 30_000)))
        // A wait that ended without a yes does not switch the limit off for good.
        delegate.startPlayback = false
        control.shouldStartPlayback(params(bufferedMs = 12_000))
        now += 5_000L
        assertFalse(control.shouldContinueLoading(params(bufferedMs = 12_000)))
    }

    @Test
    fun `a byte budget that fills first counts as memory full`() {
        var full = false
        val control = StorageRamLoadControl(FakeDelegate(continueLoading = false), { 10_000_000L }, onRamFull = { full = it }, nowMs = { 0L })
        control.shouldContinueLoading(params(bufferedMs = 6_000))
        assertTrue(full)
    }
}
