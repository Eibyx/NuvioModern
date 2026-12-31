package com.nuvio.tv.ui.screens.player

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.nuvio.tv.core.device.DeviceMemoryTier
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A picture of the video and the moment that was asked for. */
@Immutable
internal class SeekThumbnail(val positionMs: Long, val image: ImageBitmap)

/** Where the video that is playing can be read from, for its thumbnails. */
internal class ThumbnailSource(val factory: DataSource.Factory, val uri: Uri, val key: String?)

/**
 * Small pictures of the video while the person goes forwards or back.
 *
 * Android's own reader takes them, outside of this app and without the decoder of the TV that the
 * player is using, so nothing is kept in memory here but the pictures themselves. It reads through the
 * player's storage first: what is already downloaded costs no internet. It opens only when the arrow is
 * held or pressed again, and closes a few seconds after.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class SeekThumbnails(
    private val context: Context,
    private val scope: CoroutineScope,
    private val source: () -> ThumbnailSource?,
    /** Lines of the picture of the video, or 0 when it is not known yet. */
    private val videoHeight: () -> Int
) {
    private val thread = Executors.newSingleThreadExecutor { task ->
        Thread(task, "seek-thumbnails").apply { priority = Thread.MIN_PRIORITY + 1 }
    }
    private val worker = thread.asCoroutineDispatcher()
    private val wanted = MutableStateFlow<Long?>(null)
    private val pictures = NearbyPictures<ImageBitmap>(MAX_PICTURES)
    private var job: Job? = null
    private var closing: Job? = null

    // Opened and closed only by the worker; anyone can cancel it.
    @Volatile
    private var reader: VideoFrames? = null
    private var readerSource: ThumbnailSource? = null

    private var picturesOf: ThumbnailSource? = null
    private var failures = 0
    private var reachMs = 0L
    private var gaveUpOn: ThumbnailSource? = null

    var enabled = true

    private val _shown = MutableStateFlow<SeekThumbnail?>(null)
    val shown: StateFlow<SeekThumbnail?> = _shown.asStateFlow()

    /** The place the person is looking for, or null when the search is over. */
    fun want(positionMs: Long?, durationMs: Long) {
        if (positionMs == null) {
            stop()
            return
        }
        val from = source()
        if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1 || from == null || from === gaveUpOn) return
        if (durationMs <= 0L || (job?.isActive != true && !fits())) return
        if (from !== picturesOf) {
            job?.cancel()
            job = null
            pictures.clear()
            picturesOf = from
            failures = 0
        }
        closing?.cancel()
        val place = thumbnailPlace(positionMs, durationMs)
        reachMs = durationMs / 20L
        wanted.value = place
        show()
        if (job?.isActive != true) job = scope.launch { work(from) }
    }

    fun release() {
        stop()
        closing?.cancel()
        pictures.clear()
        reader?.cancel()
        // Not in the scope of the player, which is gone by now. The thread ends after this.
        runCatching { thread.execute { closeReader() } }
        thread.shutdown()
    }

    private fun stop() {
        if (wanted.value == null && _shown.value == null) return
        wanted.value = null
        _shown.value = null
        job?.cancel()
        job = null
        closing?.cancel()
        closing = scope.launch {
            delay(CLOSE_AFTER_MS)
            reader?.cancel()
            withContext(worker) { closeReader() }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    private suspend fun work(from: ThumbnailSource) {
        // One press of the arrow is over before this: it does not need a picture.
        delay(FIRST_WAIT_MS)
        wanted.filterNotNull().conflate().collect { place ->
            if (pictures.has(place)) return@collect
            val image = withContext(worker) { frame(from, place) }
            if (from !== picturesOf) return@collect
            if (image == null) {
                failures++
                if (failures >= MAX_FAILURES && pictures.isEmpty()) {
                    Log.i(TAG, "No thumbnails for this video")
                    gaveUpOn = from
                    _shown.value = null
                    job?.cancel()
                }
                return@collect
            }
            failures = 0
            pictures.put(place, image)
            show()
        }
    }

    /** The nearest picture there is, unless it is of quite another part of the video. */
    private fun show() {
        val place = wanted.value ?: return
        val (at, image) = pictures.nearest(place) ?: return
        if (abs(at - place) <= reachMs && _shown.value?.positionMs != at) _shown.value = SeekThumbnail(at, image)
    }

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    private fun frame(from: ThumbnailSource, positionMs: Long): ImageBitmap? = runCatching {
        if (readerSource !== from || reader?.cancelled == true) closeReader()
        val open = reader ?: VideoFrames(from).also {
            reader = it
            readerSource = from
        }
        open.at(positionMs)?.asImageBitmap()
    }.onFailure { error ->
        Log.i(TAG, "Thumbnail failed: ${error.javaClass.simpleName}")
        closeReader()
    }.getOrNull()

    private fun closeReader() {
        reader?.let { open -> runCatching { open.close() } }
        reader = null
        readerSource = null
    }

    /** A 4K picture opened in the memory of a small TV is not worth a thumbnail, nor is any when it is short. */
    private fun fits(): Boolean {
        if (DeviceMemoryTier.isLowRam && videoHeight() > MAX_LINES_ON_SMALL_TV) return false
        val memory = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memory) ?: return true
        return !memory.lowMemory && memory.availMem - memory.threshold > MIN_SPARE_BYTES
    }

    private companion object {
        const val TAG = "SeekThumbnails"
        const val FIRST_WAIT_MS = 350L
        const val CLOSE_AFTER_MS = 5_000L
        const val MAX_FAILURES = 3
        const val MAX_PICTURES = 30
        const val MAX_LINES_ON_SMALL_TV = 1_100
        const val MIN_SPARE_BYTES = 48L * 1024L * 1024L
    }
}

/** The moments that get a picture: one every few seconds, so that going back over them costs nothing. */
internal fun thumbnailPlace(positionMs: Long, durationMs: Long): Long {
    val step = (durationMs / 600L).coerceIn(2_000L, 10_000L)
    return ((positionMs.coerceIn(0L, durationMs) + step / 2L) / step * step).coerceAtMost(durationMs)
}

/** The last pictures, by the moment they are of. */
internal class NearbyPictures<T>(private val max: Int) {
    private val kept = LinkedHashMap<Long, T>()

    fun has(place: Long): Boolean = kept.containsKey(place)

    fun isEmpty(): Boolean = kept.isEmpty()

    fun clear() = kept.clear()

    fun put(place: Long, picture: T) {
        kept.remove(place)
        kept[place] = picture
        while (kept.size > max) kept.remove(kept.keys.first())
    }

    fun nearest(place: Long): Pair<Long, T>? =
        kept.entries.minByOrNull { abs(it.key - place) }?.let { it.key to it.value }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class VideoFrames(source: ThumbnailSource) {
    private val blocks = VideoBlocks(source.factory, source.uri, source.key)
    private val retriever = MediaMetadataRetriever()
    private var opened = false

    val cancelled: Boolean get() = blocks.closed

    // Apart from the constructor: it reads the index of the file, and that can be cancelled too.
    private fun open() {
        retriever.setDataSource(object : MediaDataSource() {
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
                try {
                    blocks.read(position, buffer, offset, size)
                } catch (error: IOException) {
                    Log.i(TAG, "Read failed: ${error.javaClass.simpleName}")
                    -1
                }

            override fun getSize(): Long = blocks.length

            override fun close() = Unit
        })
        opened = true
    }

    @RequiresApi(Build.VERSION_CODES.O_MR1)
    fun at(positionMs: Long): Bitmap? {
        if (!opened) open()
        val us = positionMs * 1_000L
        // The closest whole picture of the file: the ones in between would need the ones before them.
        val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val params = MediaMetadataRetriever.BitmapParams().apply { preferredConfig = Bitmap.Config.RGB_565 }
            return retriever.getScaledFrameAtTime(us, option, WIDTH, HEIGHT, params)
        }
        return retriever.getScaledFrameAtTime(us, option, WIDTH, HEIGHT)
    }

    /** From any thread: a read that is under way ends without a picture. */
    fun cancel() {
        blocks.closed = true
    }

    fun close() {
        cancel()
        runCatching { retriever.release() }
        blocks.clear()
    }

    private companion object {
        const val TAG = "SeekThumbnails"
        const val WIDTH = 320
        const val HEIGHT = 180
    }
}

/**
 * The bytes of the video, asked for in blocks. The reader of Android asks for a handful at a time, here
 * and there; each block is one whole answer, so its connection is used again for the next.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class VideoBlocks(
    private val factory: DataSource.Factory,
    private val uri: Uri,
    private val key: String?,
    private val blockBytes: Int = 512 * 1024,
    private val keptBlocks: Int = 4
) {
    private val blocks = object : LinkedHashMap<Long, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>): Boolean = size > keptBlocks
    }

    @Volatile
    var closed = false

    /** The whole length of the file, or -1 when the server does not say it. */
    val length: Long by lazy {
        val probe = factory.createDataSource()
        try {
            probe.open(spec(0L, C.LENGTH_UNSET.toLong())).takeIf { it != C.LENGTH_UNSET.toLong() } ?: -1L
        } catch (error: IOException) {
            -1L
        } finally {
            runCatching { probe.close() }
        }
    }

    @Synchronized
    fun read(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || position < 0L) return -1
        if (size == 0) return 0
        val total = length
        if (total in 0..position) return -1
        val index = position / blockBytes
        val block = blocks[index] ?: load(index, total).also { blocks[index] = it }
        val from = (position - index * blockBytes).toInt()
        if (from >= block.size) return -1
        val count = minOf(size, block.size - from)
        block.copyInto(buffer, offset, from, from + count)
        return count
    }

    @Synchronized
    fun clear() = blocks.clear()

    private fun load(index: Long, total: Long): ByteArray {
        val start = index * blockBytes
        val size = if (total >= 0L) minOf(blockBytes.toLong(), total - start).toInt() else blockBytes
        val bytes = ByteArray(size)
        var filled = 0
        val connection = factory.createDataSource()
        try {
            connection.open(spec(start, size.toLong()))
            while (filled < size) {
                if (closed) throw IOException("closed")
                val read = connection.read(bytes, filled, minOf(size - filled, READ_BYTES))
                if (read == C.RESULT_END_OF_INPUT) break
                filled += read
            }
        } finally {
            runCatching { connection.close() }
        }
        return if (filled == size) bytes else bytes.copyOf(filled)
    }

    private fun spec(position: Long, length: Long): DataSpec =
        DataSpec.Builder().setUri(uri).setKey(key).setPosition(position).setLength(length).build()

    private companion object {
        const val READ_BYTES = 64 * 1024
    }
}
