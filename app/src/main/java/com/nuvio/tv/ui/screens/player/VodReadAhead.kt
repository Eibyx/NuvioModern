package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadataMutations
import java.io.IOException
import java.io.InterruptedIOException

/**
 * Downloads the video ahead of the player into the TV's storage, so memory only has to hold the next
 * seconds. Adapted from chrisk325/NuvioTV (GPL-3.0), cut down to one connection for a 1 GB TV.
 *
 * The player's cache source is read-only while this runs: a writing reader locks every byte from its
 * read point to the next stored part, which would leave nothing for the read-ahead to write. As a pure
 * reader it takes the network only where the read-ahead has not been, and moves onto storage the moment
 * it reaches what the read-ahead wrote.
 *
 * Memory holds [RAM_SECONDS] once storage has what follows, and [RAM_SECONDS_BEFORE_STORAGE] until then.
 * If the read-ahead cannot do its part (no space, a server that does not serve parts, three failures in
 * a row) the limit goes away and the player buffers in memory as it does without it.
 */
@UnstableApi
internal object VodReadAhead {

    private const val TAG = "VodReadAhead"

    data class PlaybackState(
        val positionMs: Long,
        val bufferedPositionMs: Long,
        val durationMs: Long,
        val isPlaying: Boolean,
        val isBuffering: Boolean
    ) {
        val userPaused: Boolean get() = !isPlaying && !isBuffering
        val bufferedAheadMs: Long get() = (bufferedPositionMs - positionMs).coerceAtLeast(0L)
    }

    /** Set by the player controller, read on the read-ahead thread. Null means stand aside (the app is not on screen). */
    @Volatile var playbackStateProvider: (() -> PlaybackState?)? = null

    /**
     * Memory holds all it is going to, by time or by bytes. A high-bitrate file can fill the byte
     * budget before it reaches the seconds the read-ahead waits for.
     */
    @Volatile var ramFull: Boolean = false

    @Volatile private var trackedKey: String? = null
    @Volatile private var frontierBytes: Long = -1L
    @Volatile private var prefetcher: Prefetcher? = null
    private var owner: Any? = null
    private val lock = Any()

    /** [sessionOwner] is the factory that started it; only it can stop it (see [stop]). */
    fun start(
        sessionOwner: Any,
        cache: Cache,
        upstreamFactory: DataSource.Factory,
        uri: Uri,
        key: String,
        leadCapBytes: Long,
        fileLength: () -> Long
    ) {
        synchronized(lock) {
            stopLocked()
            owner = sessionOwner
            trackedKey = key
            frontierBytes = -1L
            ramFull = false
            Log.i(TAG, "start: leadCap=${leadCapBytes / MB} MB")
            prefetcher = Prefetcher(cache, upstreamFactory, uri, key, leadCapBytes, fileLength).also { it.start() }
        }
    }

    /**
     * Stops the read-ahead if [sessionOwner] started it. A player closing after the next one has
     * already started must not stop the new one's read-ahead.
     */
    fun stop(sessionOwner: Any) {
        synchronized(lock) {
            if (owner === sessionOwner) stopLocked()
        }
    }

    private fun stopLocked() {
        prefetcher?.shutdown()
        prefetcher = null
        owner = null
        trackedKey = null
        frontierBytes = -1L
    }

    /** How much the player should keep in memory, or -1 when storage is not holding the rest. */
    fun ramLimitUs(): Long = prefetcher?.ramLimitUs() ?: -1L

    /** Bytes stored past the player's read point, or -1 when the read-ahead is not running. */
    fun storedAheadBytes(): Long = prefetcher?.storedAheadBytes ?: -1L

    /**
     * Below the comfort level the player needs the link more than storage does, so only a paused
     * player, or one whose memory is full or nearly so, shares it with the read-ahead.
     */
    internal fun mayDownload(wasDownloading: Boolean, state: PlaybackState, ramFull: Boolean): Boolean {
        val startMs = RAM_SECONDS * 800L
        val neededMs = if (wasDownloading) startMs / 2 else startMs
        return state.userPaused || ramFull || state.bufferedAheadMs >= neededMs
    }

    /**
     * Memory's share in microseconds, or -1 for no limit. [ready] is whether the file can be read by
     * parts and its length is known, which takes a moment after the start.
     */
    internal fun ramLimitUs(broken: Boolean, ready: Boolean, storageHoldsNext: Boolean, sinceStartMs: Long, failuresInARow: Int): Long = when {
        broken || failuresInARow >= MAX_FAILURES_BEFORE_RAM -> -1L
        !ready && sinceStartMs >= READY_GRACE_MS -> -1L
        storageHoldsNext -> RAM_SECONDS * C.MICROS_PER_SECOND
        else -> RAM_SECONDS_BEFORE_STORAGE * C.MICROS_PER_SECOND
    }

    /**
     * Room left for the player's own network read, which runs ahead of its read point: about ten
     * seconds of this file, so a light file does not wait a minute to reach what is stored.
     */
    internal fun gapBytes(fileLength: Long, durationMs: Long): Long {
        if (fileLength <= 0L || durationMs <= 0L) return MAX_GAP_BYTES
        return (fileLength * GAP_MS / durationMs).coerceIn(MIN_GAP_BYTES, MAX_GAP_BYTES)
    }

    /**
     * The byte the player has read up to in [key], or -1 when unknown. The cleaning keeps what is
     * behind the playhead relative to this, since the estimate from the duration can run ahead of the
     * real read point on variable-bitrate files.
     */
    fun frontierFor(key: String): Long = if (key == trackedKey) frontierBytes else -1L

    internal fun reportRead(key: String, endPosition: Long, bytesSinceOpen: Long) {
        // Short reads at the head or tail (container index lookups) are not where playback is.
        if (bytesSinceOpen < STREAMING_READ_BYTES || key != trackedKey) return
        frontierBytes = endPosition
    }

    private class Prefetcher(
        private val cache: Cache,
        private val upstreamFactory: DataSource.Factory,
        private val uri: Uri,
        private val key: String,
        private val leadCapBytes: Long,
        private val fileLength: () -> Long
    ) : Thread("VodReadAhead") {

        @Volatile private var running = true
        @Volatile private var broken = false
        @Volatile private var length = -1L
        @Volatile private var failuresInARow = 0
        @Volatile private var storageHoldsNext = false
        @Volatile var storedAheadBytes = 0L
            private set
        @Volatile private var currentWriter: CacheWriter? = null

        private val startedAtMs = SystemClock.elapsedRealtime()
        private var downloading = false
        private var lastStorageCheckMs = 0L
        private var announced = false
        private val copyBuffer = ByteArray(COPY_BUFFER_BYTES)
        private val cacheDataSource: CacheDataSource = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache).setFragmentSize(FRAGMENT_BYTES))
            // The player only reads, so nothing holds a lock for long; waiting is better than
            // falling through to a download of the same bytes that is not stored.
            .setFlags(CacheDataSource.FLAG_BLOCK_ON_CACHE)
            .createDataSource()

        init {
            isDaemon = true
            priority = NORM_PRIORITY - 1
        }

        fun shutdown() {
            running = false
            currentWriter?.cancel()
            interrupt()
        }

        fun ramLimitUs(): Long =
            ramLimitUs(broken, length > 0L, storageHoldsNext, SystemClock.elapsedRealtime() - startedAtMs, failuresInARow)

        override fun run() {
            while (running && !broken) {
                try {
                    step()
                } catch (e: InterruptedException) {
                    if (!running) break
                } catch (e: InterruptedIOException) {
                    if (!running) break
                } catch (e: CacheDataSink.CacheDataSinkException) {
                    giveUp("storage cannot be written (${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName})")
                } catch (e: IOException) {
                    if (!running) break
                    failuresInARow++
                    if (failuresInARow >= MAX_FAILURES) {
                        giveUp("the download failed $failuresInARow times (${e.javaClass.simpleName})")
                        break
                    }
                    if (failuresInARow == MAX_FAILURES_BEFORE_RAM) {
                        KaiPlaybackDiagnostics.record("storage", "download into storage failed $failuresInARow times; memory buffers as before")
                    }
                    val backoffMs = (FAILURE_BACKOFF_MS shl (failuresInARow - 1).coerceAtMost(4)).coerceAtMost(MAX_FAILURE_BACKOFF_MS)
                    Log.w(TAG, "part failed ($failuresInARow): ${e.javaClass.simpleName}; retry in ${backoffMs}ms")
                    if (!sleepQuietly(backoffMs)) break
                } catch (t: Throwable) {
                    if (running) giveUp(t.javaClass.simpleName)
                }
            }
            Log.i(TAG, "stopped")
        }

        /** From here on the player buffers in memory, as it does without the read-ahead. */
        private fun giveUp(reason: String) {
            broken = true
            storageHoldsNext = false
            KaiPlaybackDiagnostics.record("storage", "not used: $reason")
        }

        private fun step() {
            val state = playbackStateProvider?.invoke()
            val frontier = frontierBytes
            checkStorage(frontier)
            if (state == null || frontier < 0L || state.durationMs <= 0L) {
                downloading = false
                sleep(POLL_MS)
                return
            }
            downloading = mayDownload(downloading, state, ramFull)
            if (!downloading) {
                sleep(POLL_MS)
                return
            }
            if (length <= 0L && !resolveLength()) return
            val until = minOf(length, frontier + leadCapBytes)
            val hole = firstHole(frontier + gapBytes(length, state.durationMs), until)
            if (hole == null) {
                sleep(IDLE_MS)
                return
            }
            fetch(hole.first, hole.second)
        }

        private fun resolveLength(): Boolean {
            val found = fileLength()
            if (found <= 0L) {
                giveUp("the server does not serve the file by parts")
                return false
            }
            // The player's read-only source then knows how far each read may go.
            runCatching {
                val mutations = ContentMetadataMutations()
                ContentMetadataMutations.setContentLength(mutations, found)
                cache.applyContentMetadataMutations(key, mutations)
            }
            length = found
            return true
        }

        /** The first part of [from, until) that is not stored, at most [CHUNK_BYTES] long. */
        private fun firstHole(from: Long, until: Long): Pair<Long, Long>? {
            var position = from
            while (position < until) {
                val stored = cache.getCachedLength(key, position, until - position)
                if (stored > 0L) {
                    position += stored
                    continue
                }
                val hole = if (stored < 0L) -stored else until - position
                return position to minOf(hole, CHUNK_BYTES, until - position)
            }
            return null
        }

        private fun fetch(position: Long, chunkLength: Long) {
            val spec = DataSpec.Builder().setUri(uri).setKey(key).setPosition(position).setLength(chunkLength)
                // Without it the whole part would be one file, unreadable until it is complete.
                .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                .build()
            var newBytes = 0L
            lateinit var writer: CacheWriter
            writer = CacheWriter(cacheDataSource, spec, copyBuffer) { _, bytesCached, newBytesCached ->
                newBytes += newBytesCached
                checkStorage(frontierBytes)
                if (shouldAbandon(position, chunkLength, bytesCached)) writer.cancel()
            }
            currentWriter = writer
            try {
                writer.cache()
            } catch (e: InterruptedIOException) {
                if (!running) throw e
                // Abandoned on purpose: the player caught up, seeked away, or needs the link.
            } finally {
                currentWriter = null
            }
            if (newBytes > 0L) failuresInARow = 0
        }

        private fun shouldAbandon(position: Long, chunkLength: Long, bytesCached: Long): Boolean {
            if (!running) return true
            val state = playbackStateProvider?.invoke() ?: return true
            val frontier = frontierBytes
            if (frontier >= 0L) {
                // The player is reading from the network at or near what this part is writing,
                // so carrying on would download the same bytes twice.
                if (frontier + gapBytes(length, state.durationMs) / 4 > position + bytesCached) return true
                // A seek backwards put this part beyond what the cache can hold ahead.
                if (position > frontier + leadCapBytes) return true
            }
            return !mayDownload(true, state, ramFull)
        }

        /**
         * Looks at what storage has past the read point. Done here and not when the player asks: the
         * cache's lock is also held while a part is saved, and the playback thread must never wait for that.
         */
        private fun checkStorage(frontier: Long) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastStorageCheckMs < STORAGE_CHECK_MS) return
            lastStorageCheckMs = now
            if (frontier < 0L || length <= 0L) {
                storageHoldsNext = false
                return
            }
            val stored = runCatching { cache.getCachedLength(key, frontier, leadCapBytes) }.getOrDefault(0L).coerceAtLeast(0L)
            storedAheadBytes = stored
            storageHoldsNext = stored >= minOf(FRAGMENT_BYTES, length - frontier)
            if (storageHoldsNext && !announced) {
                announced = true
                KaiPlaybackDiagnostics.record("storage", "video ahead kept in storage, up to ${leadCapBytes / MB} MB; $RAM_SECONDS s in memory")
            }
        }

        private fun sleepQuietly(ms: Long): Boolean = try {
            sleep(ms)
            true
        } catch (_: InterruptedException) {
            running
        }
    }

    private const val MB = 1024L * 1024L
    /** Less than this ahead is not worth writing to storage: a couple of minutes of an episode. */
    const val MIN_LEAD_CAP_BYTES = 128L * MB
    internal const val RAM_SECONDS = 10L
    internal const val RAM_SECONDS_BEFORE_STORAGE = 20L
    private const val CHUNK_BYTES = 16L * MB
    // Small parts so the player sees written data soon; each one is a file.
    private const val FRAGMENT_BYTES = 4L * MB
    private const val COPY_BUFFER_BYTES = 128 * 1024
    private const val GAP_MS = 10_000L
    internal const val MIN_GAP_BYTES = 4L * MB
    internal const val MAX_GAP_BYTES = 32L * MB
    private const val STREAMING_READ_BYTES = 1L * MB
    private const val MAX_FAILURES_BEFORE_RAM = 3
    private const val MAX_FAILURES = 8
    internal const val READY_GRACE_MS = 30_000L
    private const val POLL_MS = 500L
    private const val IDLE_MS = 1_000L
    private const val STORAGE_CHECK_MS = 500L
    private const val FAILURE_BACKOFF_MS = 2_000L
    private const val MAX_FAILURE_BACKOFF_MS = 30_000L
}

/** Reports how far the player has read in the stream, for [VodReadAhead]; costs a field update per read. */
@UnstableApi
internal class ReadFrontierDataSource(private val delegate: DataSource) : DataSource {

    private var key: String? = null
    private var position = 0L
    private var bytesSinceOpen = 0L

    override fun addTransferListener(transferListener: TransferListener) = delegate.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val opened = delegate.open(dataSpec)
        key = dataSpec.key ?: dataSpec.uri.toString()
        position = dataSpec.position
        bytesSinceOpen = 0L
        return opened
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = delegate.read(buffer, offset, length)
        if (read > 0) {
            position += read
            bytesSinceOpen += read
            key?.let { VodReadAhead.reportRead(it, position, bytesSinceOpen) }
        }
        return read
    }

    override fun getUri(): Uri? = delegate.uri

    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

    override fun close() {
        key = null
        delegate.close()
    }
}
