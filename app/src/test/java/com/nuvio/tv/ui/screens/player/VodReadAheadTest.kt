package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class VodReadAheadTest {

    private val mb = 1024L * 1024L

    private fun state(aheadMs: Long, playing: Boolean = true, buffering: Boolean = false) =
        VodReadAhead.PlaybackState(60_000L, 60_000L + aheadMs, 1_440_000L, playing, buffering)

    @Test
    fun `the player's own seconds come first`() {
        assertFalse(VodReadAhead.mayDownload(false, state(5_000), ramFull = false))
        assertTrue(VodReadAhead.mayDownload(false, state(9_000), ramFull = false))
        // Once running, it stands aside only when memory runs low.
        assertTrue(VodReadAhead.mayDownload(true, state(5_000), ramFull = false))
        assertFalse(VodReadAhead.mayDownload(true, state(3_000), ramFull = false))
    }

    @Test
    fun `a pause or a full memory lets it download`() {
        assertTrue(VodReadAhead.mayDownload(false, state(0, playing = false), ramFull = false))
        assertTrue(VodReadAhead.mayDownload(false, state(6_000), ramFull = true))
        // Waiting for the picture is not a pause.
        assertFalse(VodReadAhead.mayDownload(false, state(0, playing = false, buffering = true), ramFull = false))
    }

    @Test
    fun `memory holds ten seconds once storage has what follows`() {
        assertEquals(10_000_000L, VodReadAhead.ramLimitUs(false, true, true, 60_000L, 0))
        assertEquals(20_000_000L, VodReadAhead.ramLimitUs(false, true, false, 60_000L, 0))
        assertEquals(20_000_000L, VodReadAhead.ramLimitUs(false, false, false, 1_000L, 0))
    }

    @Test
    fun `memory buffers as before when storage cannot carry the rest`() {
        assertEquals(-1L, VodReadAhead.ramLimitUs(true, true, true, 60_000L, 0))
        assertEquals(-1L, VodReadAhead.ramLimitUs(false, true, false, 60_000L, 3))
        assertEquals(-1L, VodReadAhead.ramLimitUs(false, false, false, VodReadAhead.READY_GRACE_MS, 0))
    }

    @Test
    fun `the gap left to the player is about ten seconds of the file`() {
        // 1.4 GB in 24 minutes: ten seconds are about 10 MB.
        assertEquals(1_433L * mb * 10_000L / 1_440_000L, VodReadAhead.gapBytes(1_433L * mb, 1_440_000L))
        assertEquals(VodReadAhead.MIN_GAP_BYTES, VodReadAhead.gapBytes(100L * mb, 1_440_000L))
        assertEquals(VodReadAhead.MAX_GAP_BYTES, VodReadAhead.gapBytes(80_000L * mb, 7_200_000L))
        assertEquals(VodReadAhead.MAX_GAP_BYTES, VodReadAhead.gapBytes(-1L, 0L))
    }

    @Test
    fun `what is behind and what is ahead always fit in the cache`() {
        listOf(300L, 500L, 1_000L, 2_048L, 6_000L).forEach { sizeMb ->
            val max = sizeMb * mb
            val lead = PlayerMediaSourceFactory.readAheadLeadCapBytes(max)
            assertTrue(lead >= 0L)
            assertTrue(lead + PlayerMediaSourceFactory.retainBehindBytes(max) < max)
        }
        assertEquals(1_024L * mb, PlayerMediaSourceFactory.retainBehindBytes(8_192L * mb))
        // Too small to be worth writing.
        assertTrue(PlayerMediaSourceFactory.readAheadLeadCapBytes(250L * mb) < VodReadAhead.MIN_LEAD_CAP_BYTES)
        assertTrue(PlayerMediaSourceFactory.readAheadLeadCapBytes(500L * mb) >= VodReadAhead.MIN_LEAD_CAP_BYTES)
    }

    @Test
    fun `only a server that answers by parts gives the file's length`() {
        assertEquals(12_345L, PlayerMediaSourceFactory.totalFromContentRange("bytes 0-0/12345"))
        assertEquals(-1L, PlayerMediaSourceFactory.totalFromContentRange("bytes 0-0/*"))
        assertEquals(-1L, PlayerMediaSourceFactory.totalFromContentRange(null))
    }

    @Test
    fun `the length is asked with a one byte request that is always closed`() {
        val source = FakeSource(mapOf("content-range" to listOf("bytes 0-0/777")))
        val uri = mockk<Uri>(relaxed = true)
        assertEquals(777L, PlayerMediaSourceFactory.readRangedFileLength({ source }, uri))
        assertEquals(1L, source.opened?.length)
        assertTrue(source.closed)

        val whole = FakeSource(emptyMap())
        assertEquals(-1L, PlayerMediaSourceFactory.readRangedFileLength({ whole }, uri))
        assertTrue(whole.closed)
    }

    private class FakeSource(private val headers: Map<String, List<String>>) : DataSource {
        var opened: DataSpec? = null
        var closed = false
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long = 1L.also { opened = dataSpec }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
        override fun getUri(): Uri? = null
        override fun getResponseHeaders(): Map<String, List<String>> = headers
        override fun close() { closed = true }
    }
}
