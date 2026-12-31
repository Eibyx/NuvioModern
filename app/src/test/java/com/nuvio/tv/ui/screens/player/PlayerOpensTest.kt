package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.domain.model.TmdbSettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Opening a source builds [PlayerRuntimeController], whose scope runs what it launches at once
 * (Dispatchers.Main.immediate), while the rest of the controller is not there yet. Reading a property
 * declared further down closed the app on every source.
 */
class PlayerOpensTest {
    private val failures = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Unconfined + CoroutineExceptionHandler { _, e -> failures += e }
    )

    @Before
    fun setUp() {
        mockkStatic(Log::class, SystemClock::class, Resources::class)
        // The tests run as an Android older than 7, which keeps one language here.
        @Suppress("DEPRECATION")
        val setup = Configuration().apply { locale = Locale("es", "PE") }
        every { Resources.getSystem() } returns mockk(relaxed = true) { every { configuration } returns setup }
        every { Log.d(any(), any()) } returns 0
        every { Log.i(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
        every { SystemClock.elapsedRealtime() } returns 1_000L
    }

    @After
    fun tearDown() {
        scope.cancel()
        unmockkAll()
    }

    @Test
    fun `the player is built without reading what is not there yet`() {
        val context = mockk<Context>(relaxed = true)
        val controller = PlayerRuntimeController(
            context = context,
            watchProgressRepository = mockk(relaxed = true),
            metaRepository = mockk(relaxed = true) {
                every { getMetaFromPrimaryAddon(any(), any()) } returns flowOf(NetworkResult.Error("offline"))
                every { getMetaFromAllAddons(any(), any(), any()) } returns flowOf(NetworkResult.Error("offline"))
            },
            streamRepository = mockk(relaxed = true),
            addonRepository = mockk(relaxed = true) {
                every { getInstalledAddons() } returns flowOf(emptyList())
            },
            pluginManager = mockk(relaxed = true),
            subtitleRepository = mockk(relaxed = true),
            parentalGuideRepository = mockk(relaxed = true),
            trackingScrobbleCoordinator = mockk(relaxed = true),
            addonEventDispatcher = mockk(relaxed = true),
            traktEpisodeMappingService = mockk(relaxed = true),
            skipIntroRepository = mockk(relaxed = true),
            playerSettingsDataStore = mockk(relaxed = true) {
                every { playerSettings } returns flowOf(PlayerSettings())
            },
            deviceLocalPlayerPreferences = mockk(relaxed = true),
            streamLinkCacheDataStore = mockk(relaxed = true),
            streamBadgeSettingsDataStore = mockk(relaxed = true),
            bingeGroupCacheDataStore = mockk(relaxed = true),
            layoutPreferenceDataStore = mockk(relaxed = true),
            episodeShufflePlayback = mockk(relaxed = true),
            watchedItemsPreferences = mockk(relaxed = true),
            trackPreferenceDataStore = mockk(relaxed = true),
            audioDelayRouteDataStore = mockk(relaxed = true),
            torrentService = mockk(relaxed = true),
            torrentSettings = mockk(relaxed = true),
            tmdbService = mockk(relaxed = true),
            tmdbMetadataService = mockk(relaxed = true),
            tmdbSettingsDataStore = mockk(relaxed = true) {
                every { settings } returns MutableStateFlow(TmdbSettings())
            },
            directDebridResolver = mockk(relaxed = true),
            youTubeStreamResolver = mockk(relaxed = true),
            directDebridStreamPreparer = mockk(relaxed = true),
            cloudLibraryRepository = mockk(relaxed = true),
            cloudPlaybackProgressStore = mockk(relaxed = true),
            cloudPlaybackSessionStore = mockk(relaxed = true),
            streamBadgePresentation = mockk(relaxed = true),
            playbackIssueReportRepository = mockk(relaxed = true),
            tvRecommendationManager = mockk(relaxed = true),
            serverPlayback = mockk(relaxed = true),
            serverStreams = mockk(relaxed = true),
            usenetSourceSettings = mockk(relaxed = true),
            party = mockk(relaxed = true),
            profileId = 1,
            savedStateHandle = SavedStateHandle(
                mapOf(
                    "streamUrl" to "https://example.com/video.mkv",
                    "title" to "Test",
                    "contentId" to "tt1",
                    "contentType" to "series"
                )
            ),
            scope = scope
        )

        assertEquals("", failures.joinToString("\n") { it.stackTraceToString() })
        assertEquals(0L, controller.playbackTimeline.value.duration)
    }
}
