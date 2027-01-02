package com.nuvio.tv.core.cloudstorage

import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.repository.MetaRepository
import io.mockk.every
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/** The owner's case: the catalogue says Vengadores and the file in TorBox says Avengers. */
class CloudTitleNamesTest {
    private val server = MockWebServer()
    private var down = false
    private val tmdb = TmdbService(
        Retrofit.Builder().baseUrl(server.url("/3/")).addConverterFactory(MoshiConverterFactory.create()).build().create(TmdbApi::class.java)
    )

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                down -> MockResponse().setResponseCode(503)
                request.path!!.startsWith("/3/find/tt21357150") -> MockResponse().setBody("""{"movie_results":[{"id":1003596}],"tv_results":[]}""")
                request.path!!.startsWith("/3/movie/1003596") -> MockResponse().setBody(
                    """{"id":1003596,"title":"Avengers: Doomsday","original_title":"Avengers: Doomsday","translations":{"translations":[
                    {"iso_3166_1":"ES","iso_639_1":"es","name":"Español","data":{"title":"Vengadores: Doomsday","overview":"x"}},
                    {"iso_3166_1":"MX","iso_639_1":"es","name":"Español","data":{"title":"","overview":"x"}},
                    {"iso_3166_1":"DE","iso_639_1":"de","name":"Deutsch","data":{"title":"Otro","overview":"x"}}]}}"""
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private fun streams(): CloudStreams {
        val meta = mockk<Meta>(relaxed = true) {
            every { name } returns "Vengadores: Doomsday"
            every { imdbId } returns null
            every { releaseInfo } returns "2026"
            every { runtime } returns null
            every { videos } returns emptyList()
        }
        val metas = mockk<MetaRepository> { every { getCachedMeta("movie", "tt21357150") } returns meta }
        return CloudStreams(
            repository = mockk(),
            metaRepository = metas,
            originalTitle = { _, _ -> null },
            otherNames = tmdb::names,
            aliases = CloudTitleAliases(FakeCloudHttp { json("{}", 404) }),
            server = mockk()
        )
    }

    @Test
    fun `the file is found by its name in another language`() = runBlocking {
        val request = streams().request("movie", "tt21357150", null, null)!!
        assertEquals(setOf("Vengadores: Doomsday", "Avengers: Doomsday"), request.aliases.map { it.title }.toSet())
        val file = CloudFile("1", "/Avengers - Doomsday.mkv", "Avengers - Doomsday.mkv", 1, 0, "")
        assertEquals(1, CloudMatcher.match(listOf(file), request).size)
    }

    @Test
    fun `without TMDB the title of the catalogue is still searched and it is asked again later`() = runBlocking {
        down = true
        val mine = streams()
        assertEquals(listOf("Vengadores: Doomsday"), mine.request("movie", "tt21357150", null, null)!!.aliases.map { it.title })
        down = false
        assertTrue(mine.request("movie", "tt21357150", null, null)!!.aliases.any { it.title == "Avengers: Doomsday" })
    }
}
