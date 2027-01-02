package com.nuvio.tv.core.cloudstorage

import com.nuvio.tv.core.cloud.CloudLibraryItem
import com.nuvio.tv.core.cloud.CloudLibraryItemType
import com.nuvio.tv.core.cloud.CloudLibraryPlaybackResult
import com.nuvio.tv.core.cloud.CloudLibraryProviderState
import com.nuvio.tv.core.cloud.CloudLibraryRepository
import com.nuvio.tv.core.cloud.CloudLibraryUiState
import com.nuvio.tv.core.cloud.toCloudLibraryItem
import com.nuvio.tv.core.debrid.DebridProviders
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.data.mediaserver.ServerException
import com.nuvio.tv.data.mediaserver.ServerFailure
import com.nuvio.tv.data.mediaserver.ServerItemRef
import com.nuvio.tv.data.remote.dto.TorboxCloudFileDto
import com.nuvio.tv.data.remote.dto.TorboxCloudItemDto
import com.nuvio.tv.domain.model.DebridSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

class DebridLibraryStreamsTest {
    private val library = mockk<CloudLibraryRepository>()
    private val settings = MutableStateFlow(DebridSettings(torboxApiKey = "key"))
    private var now = 1_000_000L

    private fun torrent(
        id: Int,
        name: String,
        vararg paths: String,
        finished: Boolean? = true,
        present: Boolean? = true,
        type: CloudLibraryItemType = CloudLibraryItemType.Torrent
    ): CloudLibraryItem =
        TorboxCloudItemDto(
            id = id.toDouble(),
            name = name,
            files = paths.mapIndexed { index, path ->
                TorboxCloudFileDto(id = index.toDouble(), name = path, shortName = path.substringAfterLast('/'), size = 400_000_000L + index)
            },
            downloadFinished = finished,
            downloadPresent = present
        ).toCloudLibraryItem("torbox", "Torbox", type)!!

    private fun series(season: Int, episode: Int, vararg names: String, absolute: Int? = null, year: Int? = null) = CloudMatchRequest(
        isSeries = true,
        contentIds = setOf("tt1"),
        aliases = names.map { CloudTitleAlias(it) },
        year = year,
        season = season,
        episode = episode,
        absoluteEpisode = absolute,
        displayTitle = names.first()
    )

    private fun streams(request: CloudMatchRequest?) =
        DebridLibraryStreams(library, { _, _, _, _ -> request }, settings, CoroutineScope(Dispatchers.Unconfined)) { now }

    private fun keeps(vararg items: CloudLibraryItem, error: String? = null) {
        coEvery { library.refresh() } returns CloudLibraryUiState(
            isLoaded = true,
            providers = listOf(CloudLibraryProviderState(DebridProviders.Torbox, items = items.toList(), errorMessage = error))
        )
    }

    private fun names(request: CloudMatchRequest, vararg items: CloudLibraryItem): List<String> =
        DebridLibraryStreams.find(items.toList(), request).map { it.file.name }

    @Test
    fun `an episode saved in TorBox is a source that plays from a plain link`() = runBlocking {
        val name = "Captain Tsubasa Road to 2002 (2001) - S01E01.mkv"
        keeps(torrent(7, name, name))
        coEvery { library.resolvePlayback(any(), any()) } returns CloudLibraryPlaybackResult.Success("https://cdn.example/file")
        val mine = streams(series(1, 1, "Captain Tsubasa: Road to 2002", year = 2001))

        val source = mine.sources("series", "tt1:1:1", 1, 1).single()
        assertTrue(source.preferred)
        val stream = source.load().single()
        val target = stream.serverTarget!!
        assertTrue(mine.isLibraryTarget(target))
        assertFalse(target.guessed)
        assertEquals(target.item, ServerItemRef.parse(target.item.encode()))

        val session = mine.prepare(target)
        assertEquals("https://cdn.example/file", session.url)
        coVerify(exactly = 1) { library.resolvePlayback(match { it.id == "7" }, match { it.id == "0" }) }
    }

    @Test
    fun `a movie saved as a web download is found too, and a compressed file is not`() = runBlocking {
        val name = "Avengers.Doomsday.2026.1080p.WEB-DL.mkv"
        keeps(
            torrent(4, name, name, type = CloudLibraryItemType.WebDownload),
            torrent(5, "Avengers.Doomsday.2026.1080p.mkv.7z", "Avengers.Doomsday.2026.1080p.mkv.7z", type = CloudLibraryItemType.WebDownload)
        )
        coEvery { library.resolvePlayback(any(), any()) } returns CloudLibraryPlaybackResult.Success("https://cdn.example/web")
        val wanted = CloudMatchRequest(isSeries = false, contentIds = setOf("tt1"), aliases = listOf(CloudTitleAlias("Avengers: Doomsday")), year = 2026)
        val mine = streams(wanted)
        val stream = mine.sources("movie", "tt1", null, null).single().load().single()
        assertEquals(name, stream.behaviorHints?.filename)
        mine.prepare(stream.serverTarget!!)
        coVerify(exactly = 1) { library.resolvePlayback(match { it.type == CloudLibraryItemType.WebDownload && it.id == "4" }, any()) }
    }

    @Test
    fun `a file named in english is found when the catalogue is in spanish`() {
        val name = "Avengers - Doomsday.mkv"
        val mine = torrent(4, name, name, type = CloudLibraryItemType.WebDownload)
        fun movie(vararg names: String) =
            CloudMatchRequest(isSeries = false, contentIds = setOf("tt1"), aliases = names.map { CloudTitleAlias(it) }, year = 2026)
        assertEquals(listOf(name), names(movie("Avengers: Doomsday"), mine))
        assertEquals(listOf(name), names(movie("Vengadores: Doomsday", "Avengers: Doomsday"), mine))
    }

    @Test
    fun `a short series in one video is offered for the user to check`() {
        val one = torrent(1, "[EagleZora]_Hanamonogatari_[CE2D1B73]", "[EagleZora]_Hanamonogatari_[CE2D1B73].mkv")
        val found = DebridLibraryStreams.find(listOf(one), series(1, 1, "Hanamonogatari")).single()
        assertTrue(found.guessed)
        // Not when the name belongs to another season, nor when the torrent has more videos.
        val third = series(1, 1, "Monogatari").copy(aliases = listOf(CloudTitleAlias("Hanamonogatari", seasonHint = 3)))
        assertTrue(names(third, one).isEmpty())
        assertEquals(1, names(third.copy(season = 3), one).size)
        val two = torrent(2, "Hanamonogatari", "Hanamonogatari/Hanamonogatari.mkv", "Hanamonogatari/Hanamonogatari Menu.mkv")
        assertTrue(names(series(1, 1, "Hanamonogatari"), two).isEmpty())
        // The movie of a long show is not each of its episodes.
        assertTrue(names(series(1, 5, "One Piece"), torrent(3, "One Piece Movie", "One Piece Movie.mkv")).isEmpty())
    }

    @Test
    fun `a whole show in one torrent is found by its short name`() {
        val kenichi = torrent(1, "[TK] Kenichi (BD)", "[TK] Kenichi (BD)/[TK] Kenichi - 01 (BD).mkv", "[TK] Kenichi (BD)/[TK] Kenichi - 02 (BD).mkv")
        assertEquals(listOf("[TK] Kenichi - 02 (BD).mkv"), names(series(1, 2, "KenIchi: The Mightiest Disciple"), kenichi))
        // TorBox names some torrents after one of their files.
        val zoids = torrent(2, "Zoids New Century Zero - s01e08.mkv", "Zoids/Zoids New Century Zero - s01e01.mkv", "Zoids/Zoids New Century Zero - s01e08.mkv")
        assertEquals(listOf("Zoids New Century Zero - s01e01.mkv"), names(series(1, 1, "Zoids: New Century"), zoids))
    }

    @Test
    fun `without an account or with the library off there is nothing to ask`() {
        val mine = streams(null)
        assertTrue(mine.isConnected)
        settings.value = DebridSettings(torboxApiKey = "key", cloudLibraryEnabled = false)
        assertFalse(mine.isConnected)
        assertTrue(mine.sources("movie", "tt1", null, null).isEmpty())
        assertTrue(mine.sources("movie", "tt1", null, null, settings = DebridSettings()).isEmpty())
    }

    @Test
    fun `the usual ways to name a torrent are found`() {
        val wanted = series(2, 3, "Show Name", absolute = 15)
        fun finds(torrentName: String, path: String) =
            assertEquals(1, names(wanted, torrent(1, torrentName, "$torrentName/$path")).size, "$torrentName/$path")
        finds("Show.Name.S02.1080p.BluRay.x265-GRP", "Show.Name.S02E03.1080p.BluRay.x265-GRP.mkv")
        finds("[Group] Show Name S2 (1080p)", "[Group] Show Name S2 - 03 (1080p) [ABCD1234].mkv")
        finds("[Group] Show Name (Season 1+2+OVA) [BD 1080p]", "Season 2/[Group] Show Name - 03.mkv")
        finds("[Group] Show Name + OVA [BD]", "[Group] Show Name - 15 [BD].mkv")
        finds("Show Name S01-S02 + Specials", "Season 02/03 - The Third One.mkv")
        finds("Show Name", "Season 2/03. The Third One.mkv")
        finds("[VCB-Studio] Show Name", "[VCB-Studio] Show Name [15][Ma10p_1080p][x265_flac].mkv")
        finds("[Group][Show Name][01-24][1080p]", "[Group][Show Name][15][1080p][HEVC].mkv")
        // A show whose name starts with a number keeps it.
        val eightySix = series(1, 5, "86 EIGHTY-SIX")
        assertEquals(1, names(eightySix, torrent(1, "86 - Eighty-Six", "86 - Eighty-Six/86 - Eighty-Six - 05.mkv")).size)
    }

    @Test
    fun `another episode, an extra or what still downloads is not offered`() {
        val wanted = series(1, 1, "Show Name")
        assertEquals(emptyList(), names(wanted, torrent(1, "Show Name", "Show Name/Show Name - 02.mkv", "Show Name/NCOP1.mkv", "Show Name/Show Name - 01.ass")))
        runBlocking {
            keeps(
                torrent(1, "Show Name - 01.mkv", "Show Name - 01.mkv", finished = false),
                torrent(2, "Show Name - 01.mkv", "Show Name - 01.mkv", present = false)
            )
            assertEquals(emptyList(), streams(wanted).sources("series", "tt1:1:1", 1, 1).single().load())
        }
    }

    @Test
    fun `a name that is only similar is shown when nothing is exact, and never plays by itself`() = runBlocking {
        val wanted = series(3, 1, "Mushoku Tensei: Jobless Reincarnation", year = 2021)
        val short = torrent(1, "[Subs] Mushoku Tensei S3 - 01 (1080p).mkv", "[Subs] Mushoku Tensei S3 - 01 (1080p).mkv")
        keeps(short)
        val found = streams(wanted).sources("series", "tt1:3:1", 3, 1).single().load()
        assertTrue(found.single().serverTarget!!.guessed)
        assertNull(
            StreamAutoPlaySelector.selectAutoPlayStream(
                streams = found,
                mode = StreamAutoPlayMode.FIRST_STREAM,
                regexPattern = "",
                source = StreamAutoPlaySource.ALL_SOURCES,
                installedAddonNames = emptySet(),
                selectedAddons = emptySet(),
                selectedPlugins = emptySet()
            )
        )

        val exact = torrent(2, "Mushoku Tensei Jobless Reincarnation S03E01.mkv", "Mushoku Tensei Jobless Reincarnation S03E01.mkv")
        assertEquals(listOf("Mushoku Tensei Jobless Reincarnation S03E01.mkv"), names(wanted, short, exact))
    }

    @Test
    fun `an older show of the same name is not taken for the new one`() {
        val wanted = series(1, 1, "Captain Tsubasa: Road to 2002", year = 2001)
        assertEquals(emptyList(), names(wanted, torrent(1, "Captain Tsubasa (1983) - S01E01.mkv", "Captain Tsubasa (1983) - S01E01.mkv")))
    }

    @Test
    fun `a movie with a similar name needs its year`() {
        val wanted = CloudMatchRequest(isSeries = false, contentIds = setOf("tt1"), aliases = listOf(CloudTitleAlias("Avengers: Doomsday")), year = 2026)
        assertEquals(1, names(wanted, torrent(1, "Avengers.Doomsday.2026.1080p.WEB-DL.mkv", "Avengers.Doomsday.2026.1080p.WEB-DL.mkv")).size)
        assertEquals(emptyList(), names(wanted, torrent(1, "Avengers.mkv", "Avengers.mkv")))
        assertEquals(emptyList(), names(wanted, torrent(1, "The.Avengers.2012.1080p.mkv", "The.Avengers.2012.1080p.mkv")))
    }

    @Test
    fun `the page puts first what is being watched and marks its episode`() = runBlocking {
        keeps(
            torrent(9, "Another Thing", "Another Thing/Another Thing - 01.mkv"),
            torrent(3, "Show Name", "Show Name/Show Name - 10.mkv", "Show Name/Show Name - 2.mkv"),
            torrent(5, "Only documents", "Only documents/read me.txt")
        )
        val shelves = streams(series(1, 2, "Show Name")).browse("series", "tt1:1:2", 1, 2)
        assertEquals(listOf("Show Name", "Another Thing"), shelves.map { it.item.name })
        assertEquals(listOf("Show Name - 2.mkv", "Show Name - 10.mkv"), shelves.first().files.map { it.name })
        assertEquals("Show Name - 2.mkv", shelves.first().wanted?.name)
        assertFalse(shelves.last().similar)
    }

    @Test
    fun `the list is read again after a minute or when it is asked for`() = runBlocking {
        keeps(torrent(1, "Show Name - 01.mkv", "Show Name - 01.mkv"))
        val mine = streams(series(1, 1, "Show Name"))
        suspend fun search(fresh: Boolean) = mine.sources("series", "tt1:1:1", 1, 1, fresh = fresh).single().load()
        search(false)
        search(false)
        coVerify(exactly = 1) { library.refresh() }
        now += 10_000
        search(true)
        coVerify(exactly = 2) { library.refresh() }
        now += 61_000
        search(false)
        coVerify(exactly = 3) { library.refresh() }
        settings.value = DebridSettings(torboxApiKey = "another key")
        search(false)
        coVerify(exactly = 4) { library.refresh() }
    }

    @Test
    fun `a service that does not answer is an error, not an empty list`() {
        keeps(error = "timeout")
        val error = assertFailsWith<ServerException> {
            runBlocking { streams(series(1, 1, "Show Name")).sources("series", "tt1:1:1", 1, 1).single().load() }
        }
        assertEquals(ServerFailure.UNREACHABLE, error.failure)
    }

    @Test
    fun `a file whose link is refused says so`() {
        coEvery { library.resolvePlayback(any(), any()) } returns CloudLibraryPlaybackResult.Failed("no")
        val mine = streams(null)
        val item = torrent(1, "Show Name - 01.mkv", "Show Name - 01.mkv")
        val target = mine.streamOf(item, item.files.single()).serverTarget!!
        assertFailsWith<ServerException> { runBlocking { mine.prepare(target) } }
    }
}
