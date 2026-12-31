package com.nuvio.tv.core.player

import android.os.SystemClock
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * Keeps the memory buffer at [storageRamLimitUs] while storage holds what comes after it. Adapted from
 * chrisk325/NuvioTV (GPL-3.0). Everything else is the delegate's decision: this can only turn a "keep
 * loading" into a "not now". The limit is off while the player waits to start or resume, since a refill
 * can ask for more than the limit and would otherwise never be met.
 */
@UnstableApi
class StorageRamLoadControl(
    private val delegate: LoadControl,
    /** How much to keep in memory while storage holds the rest, or negative for no such limit. */
    private val storageRamLimitUs: () -> Long,
    /** Told on every decision whether memory holds all it is going to. */
    private val onRamFull: (Boolean) -> Unit = {},
    private val nowMs: () -> Long = SystemClock::elapsedRealtime
) : LoadControl {

    // Playback thread only. ExoPlayer asks shouldStartPlayback only while it waits to play.
    private var lastNotReadyAtMs = Long.MIN_VALUE

    override fun getAllocator(): Allocator = delegate.allocator

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        val delegateSays = delegate.shouldContinueLoading(parameters)
        val storageLimited = delegateSays && isStorageLimited(parameters)
        onRamFull(!delegateSays || storageLimited)
        return delegateSays && !storageLimited
    }

    private fun isStorageLimited(parameters: LoadControl.Parameters): Boolean {
        val limitUs = storageRamLimitUs()
        if (limitUs < 0L || parameters.bufferedDurationUs < limitUs) return false
        return lastNotReadyAtMs == Long.MIN_VALUE || nowMs() - lastNotReadyAtMs > NOT_READY_FRESH_MS
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean =
        delegate.shouldStartPlayback(parameters).also { ready ->
            lastNotReadyAtMs = if (ready) Long.MIN_VALUE else nowMs()
        }

    override fun shouldContinuePreloading(
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long
    ): Boolean = delegate.shouldContinuePreloading(timeline, mediaPeriodId, bufferedDurationUs)

    override fun onPrepared(playerId: PlayerId) = delegate.onPrepared(playerId)

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>
    ) = delegate.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun onStopped(playerId: PlayerId) = delegate.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) = delegate.onReleased(playerId)

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = delegate.retainBackBufferFromKeyframe(playerId)

    private companion object {
        // A waiting player asks every few milliseconds, so an older answer is from a wait that ended.
        const val NOT_READY_FRESH_MS = 1_500L
    }
}
