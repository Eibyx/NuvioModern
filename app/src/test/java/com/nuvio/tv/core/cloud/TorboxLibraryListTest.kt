package com.nuvio.tv.core.cloud

import com.nuvio.tv.data.remote.api.TorboxApi
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/** The lists as TorBox documents them in its OpenAPI file. */
class TorboxLibraryListTest {
    private val server = MockWebServer()
    private val answers = mutableMapOf<String, MockResponse>()
    private val torbox = TorboxCloudLibraryProviderApi(
        Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(MoshiConverterFactory.create(Moshi.Builder().add(KotlinJsonAdapterFactory()).build()))
            .build()
            .create(TorboxApi::class.java)
    )

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                answers[request.requestUrl!!.encodedPath.removePrefix("/v1/api/")] ?: ok("[]")
        }
    }

    private fun ok(data: String) = MockResponse().setBody("""{"success":true,"error":null,"detail":"ok","data":$data}""")

    private fun refused(code: Int, detail: String) =
        MockResponse().setResponseCode(code).setBody("""{"success":false,"error":"X","detail":"$detail","data":null}""")

    private val movie = """[{"id":812,"created_at":"2026-12-30T03:45:15Z","auth_id":"x","name":"Avengers - Doomsday.mkv","hash":"h",
        "download_state":"completed","download_speed":0,"original_url":"u","eta":0,"progress":1,"size":34886000000,"download_id":5,
        "files":[{"id":0,"md5":null,"hash":"h","name":"Avengers - Doomsday.mkv","size":34886000000,"zipped":false,"s3_path":"p","infected":false,
        "mimetype":"video/x-matroska","short_name":"Avengers - Doomsday.mkv","absolute_path":"/a/Avengers - Doomsday.mkv","opensubtitles_hash":null}],
        "active":false,"cached":true,"download_present":true,"download_finished":true,"expires_at":null,"error":null,"server":0,"tags":[],"airlocked":false},
        {"id":813,"name":"Otra","download_state":"downloading","progress":0.2,"size":0,"files":[],"active":true,"cached":false,
        "download_present":false,"download_finished":false}]"""

    @Test
    fun `a web download is read as TorBox sends it`() = runBlocking {
        answers["webdl/mylist"] = ok(movie)
        answers["usenet/mylist"] = refused(403, "Upgrade")
        val items = torbox.listItems("k").getOrThrow()
        assertEquals(listOf(true, false), items.map { it.ready })
        assertEquals("Avengers - Doomsday.mkv", items.first().playableFiles.single().name)
        assertEquals(34_886_000_000L, items.first().sizeBytes)
    }

    @Test
    fun `a list that fails is not hidden by the empty ones`() = runBlocking {
        answers["torrents/mylist"] = refused(500, "Broken")
        assertEquals("Broken", torbox.listItems("k").exceptionOrNull()?.message)
        answers["torrents/mylist"] = refused(403, "Upgrade")
        assertTrue(torbox.listItems("k").getOrThrow().isEmpty())
        answers["torrents/mylist"] = refused(500, "Broken")
        answers["webdl/mylist"] = ok(movie)
        assertEquals(2, torbox.listItems("k").getOrThrow().size)
    }

    @Test
    fun `it tells which account it is and what each list has`() = runBlocking {
        answers["user/me"] = ok("""{"id":1,"email":"someone@example.com","plan":1}""")
        val empty = torbox.check("k")
        assertEquals("som•••@example.com", empty.account)
        assertTrue(empty.nothingKept)
        answers["torrents/mylist"] = refused(500, "Broken")
        answers["webdl/mylist"] = ok(movie)
        answers["user/me"] = refused(401, "No")
        val check = torbox.check("k")
        assertNull(check.account)
        assertFalse(check.nothingKept)
        assertEquals(CloudLibraryCheckList(CloudLibraryItemType.Torrent, error = "Broken"), check.lists[0])
        assertEquals(CloudLibraryCheckList(CloudLibraryItemType.WebDownload, total = 2, ready = 1), check.lists[1])
        assertEquals("a•••@b.c", hiddenEmail("ab@b.c"))
    }
}
