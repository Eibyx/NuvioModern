package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import io.mockk.mockk
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekThumbnailsTest {
    private val video = ByteArray(1_000) { it.toByte() }

    private inner class Server(private val saysLength: Boolean = true) : DataSource.Factory {
        val asked = mutableListOf<Pair<Long, Long>>()

        override fun createDataSource(): DataSource = object : DataSource {
            private var at = 0
            private var end = 0
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun open(dataSpec: DataSpec): Long {
                asked += dataSpec.position to dataSpec.length
                at = dataSpec.position.toInt()
                val whole = dataSpec.length == C.LENGTH_UNSET.toLong()
                end = if (whole) video.size else minOf(video.size, at + dataSpec.length.toInt())
                return if (whole && !saysLength) C.LENGTH_UNSET.toLong() else (end - at).toLong()
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (at >= end) return C.RESULT_END_OF_INPUT
                val count = minOf(length, end - at, 7)
                video.copyInto(buffer, offset, at, at + count)
                at += count
                return count
            }
            override fun getUri(): Uri? = null
            override fun close() = Unit
        }
    }

    private fun blocks(server: Server) = VideoBlocks(server, mockk(), null, blockBytes = 100, keptBlocks = 2)

    private fun VideoBlocks.readAll(position: Long, size: Int): ByteArray {
        val out = ByteArray(size)
        var done = 0
        while (done < size) {
            val count = read(position + done, out, done, size - done)
            if (count <= 0) break
            done += count
        }
        return out.copyOf(done)
    }

    @Test
    fun `reads across blocks and stops at the end of the file`() {
        val blocks = blocks(Server())
        assertArrayEquals(video.copyOfRange(90, 215), blocks.readAll(90, 125))
        assertArrayEquals(video.copyOfRange(950, 1_000), blocks.readAll(950, 200))
        assertEquals(-1, blocks.read(1_000, ByteArray(4), 0, 4))
        assertEquals(1_000L, blocks.length)
    }

    @Test
    fun `a file of unknown length still ends`() {
        val blocks = blocks(Server(saysLength = false))
        assertEquals(-1L, blocks.length)
        assertArrayEquals(video.copyOfRange(980, 1_000), blocks.readAll(980, 60))
    }

    @Test
    fun `small reads in the same place ask the server once`() {
        val server = Server()
        val blocks = blocks(server)
        repeat(20) { blocks.read(200L + it, ByteArray(1), 0, 1) }
        assertEquals(listOf(200L to 100L), server.asked.filter { it.second != C.LENGTH_UNSET.toLong() })
    }

    @Test
    fun `once closed it reads nothing`() {
        val blocks = blocks(Server())
        blocks.closed = true
        assertEquals(-1, blocks.read(0, ByteArray(4), 0, 4))
    }

    @Test
    fun `a failure of the server is not taken for the end of the file`() {
        val failing = DataSource.Factory { throw IOException("down") }
        val blocks = VideoBlocks(failing, mockk(), null, blockBytes = 100, keptBlocks = 2)
        assertThrows(IOException::class.java) { blocks.read(0, ByteArray(4), 0, 4) }
    }

    @Test
    fun `places are a few seconds apart and inside the video`() {
        val episode = 24 * 60_000L
        assertEquals(thumbnailPlace(60_000L, episode), thumbnailPlace(60_900L, episode))
        assertEquals(episode, thumbnailPlace(episode + 5_000L, episode))
        assertEquals(0L, thumbnailPlace(-10L, episode))
    }

    @Test
    fun `the nearest picture is shown and the oldest is let go`() {
        val pictures = NearbyPictures<String>(2)
        assertNull(pictures.nearest(0))
        pictures.put(0, "a")
        pictures.put(10_000, "b")
        assertEquals(10_000L to "b", pictures.nearest(7_000))
        pictures.put(20_000, "c")
        assertFalse(pictures.has(0))
        assertTrue(pictures.has(20_000))
    }
}
