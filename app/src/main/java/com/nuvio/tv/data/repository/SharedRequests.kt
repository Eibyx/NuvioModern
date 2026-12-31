package com.nuvio.tv.data.repository

import java.util.concurrent.ConcurrentMap
import kotlinx.coroutines.Deferred

/**
 * The request for [key] that is under way, or a new one. [request] must make it with
 * `CoroutineStart.LAZY`: it starts once it is in the map. One that failed at once, with the TV not
 * connected yet, took itself out before being put in, stayed there finished, and its failure was the
 * answer for everyone until the app was closed.
 */
internal fun <T> ConcurrentMap<String, Deferred<T>>.joinOrStart(key: String, request: () -> Deferred<T>): Deferred<T> {
    get(key)?.let { return it }
    val mine = request()
    val other = putIfAbsent(key, mine)
    if (other != null) {
        mine.cancel()
        return other
    }
    mine.start()
    return mine
}
