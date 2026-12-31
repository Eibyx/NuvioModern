package com.nuvio.tv.data.repository

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedRequestsTest {
    private val underWay = ConcurrentHashMap<String, Deferred<Int>>()
    private var made = 0

    // Unconfined runs the request in the same thread, so it is over before the call returns.
    private fun ask(answer: suspend () -> Int) = underWay.joinOrStart("title") {
        CoroutineScope(Dispatchers.Unconfined).async(start = CoroutineStart.LAZY) {
            try {
                made++
                answer()
            } finally {
                underWay.remove("title")
            }
        }
    }

    @Test
    fun `a request that ends at once is not kept as the answer of the next one`() = runBlocking {
        assertEquals(0, ask { 0 }.await())
        assertTrue(underWay.isEmpty())
        assertEquals(1, ask { 1 }.await())
        assertEquals(2, made)
    }

    @Test
    fun `who asks meanwhile gets the same request`() = runBlocking {
        val server = CompletableDeferred<Int>()
        val first = ask { server.await() }
        val second = ask { 5 }
        assertSame(first, second)
        server.complete(3)
        assertEquals(3, second.await())
        assertEquals(1, made)
    }
}
