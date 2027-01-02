package com.nuvio.tv.core.cloud

import com.nuvio.tv.core.debrid.DebridProvider

interface CloudLibraryProviderApi {
    val provider: DebridProvider

    suspend fun listItems(apiKey: String): Result<List<CloudLibraryItem>>

    /** Tells which account it is and what each list answers. Null when the service cannot say it. */
    suspend fun check(apiKey: String): CloudLibraryCheck? = null

    suspend fun resolvePlayback(
        apiKey: String,
        item: CloudLibraryItem,
        file: CloudLibraryFile
    ): CloudLibraryPlaybackResult
}
