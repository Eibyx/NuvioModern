package com.nuvio.tv.core.calendar

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.player.PlayerSessionTracker
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.EpisodeScheduleResult
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.isWatchedAsOneItem
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** A title the person asked to be told about. */
@Serializable
data class ReleaseReminder(
    val contentId: String,
    val contentType: String,
    val name: String,
    val poster: String? = null,
    /** A series goes on being watched for when its known episodes run out; a movie comes out once. */
    val series: Boolean = false,
    val upcoming: List<UpcomingRelease> = emptyList(),
    val checkedAt: Long = 0L
)

/** What came out of one title since the app was last open. */
data class DueRelease(val reminder: ReleaseReminder, val releases: List<UpcomingRelease>)

/** Nobody wants to be told of what came out this long ago. */
private val OLD_NEWS: Duration = Duration.ofDays(14)

/** How long the dates of a series are trusted before asking for them again. */
private val DATES_LAST: Duration = Duration.ofDays(2)

internal data class ReminderCheck(val due: List<DueRelease>, val left: List<ReleaseReminder>)

/** Takes what has come out from the list: each release is told once. */
internal fun checkReminders(
    reminders: List<ReleaseReminder>,
    now: Instant,
    zone: ZoneId,
    isWatched: (ReleaseReminder, UpcomingRelease) -> Boolean
): ReminderCheck {
    val due = mutableListOf<DueRelease>()
    val left = reminders.mapNotNull { reminder ->
        val (out, toCome) = reminder.upcoming.partition { release -> release.at(zone)?.isAfter(now) != true }
        val news = out.filter { release ->
            val at = release.at(zone)
            at != null && !at.isBefore(now.minus(OLD_NEWS)) && !isWatched(reminder, release)
        }
        if (news.isNotEmpty()) due += DueRelease(reminder, news)
        reminder.copy(upcoming = toCome).takeIf { reminder.series || toCome.isNotEmpty() }
    }
    return ReminderCheck(due, left)
}

/**
 * The titles each profile asked to be told about. Nothing runs while the app is closed: it looks at
 * the dates it has saved when the app is opened, and asks the add-ons for new ones only when those of
 * a series are old, one title at a time and never during a video.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class ReleaseReminders @Inject constructor(
    @ApplicationContext private val context: Context,
    private val profileManager: ProfileManager,
    private val metaRepository: MetaRepository,
    private val watchProgressRepository: WatchProgressRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(ReleaseReminder.serializer())
    private val lock = Any()
    private val changes = MutableStateFlow(0)
    private var checking: Job? = null

    /** What the active profile asked for. */
    val reminders: StateFlow<List<ReleaseReminder>> =
        combine(profileManager.activeProfileId, changes) { profile, _ -> read(profile) }
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _due = MutableStateFlow<List<DueRelease>>(emptyList())

    /** What the person has to be told now. */
    val due: StateFlow<List<DueRelease>> = _due.asStateFlow()

    /** Turns the reminder of a title on or off. */
    fun toggle(meta: Meta) {
        val profile = profileManager.activeProfileId.value
        scope.launch {
            edit(profile) { all ->
                if (all.any { it.contentId == meta.id }) all.filterNot { it.contentId == meta.id }
                else all + reminderOf(meta)
            }
        }
    }

    /** The page of a title was opened: its dates are fresh. */
    fun refresh(meta: Meta) {
        val profile = profileManager.activeProfileId.value
        scope.launch {
            edit(profile) { all -> all.map { if (it.contentId == meta.id) reminderOf(meta) else it } }
        }
    }

    /** Looks for news. Called when the app comes to the front. */
    fun check() {
        if (checking?.isActive == true) return
        checking = scope.launch {
            profileManager.activeProfileReady.first { it }
            val profile = profileManager.activeProfileId.value
            if (read(profile).isEmpty()) return@launch
            announce(profile)
            // The home screen loads first: this is never in a hurry.
            delay(REFRESH_DELAY_MS)
            renewDates(profile)
        }
    }

    fun told() {
        _due.value = emptyList()
    }

    private suspend fun announce(profile: Int) {
        val watched = runCatching { watchProgressRepository.getWatchedShowEpisodes() }.getOrDefault(emptyMap())
        var found = emptyList<DueRelease>()
        edit(profile) { all ->
            val result = checkReminders(all, Instant.now(), ZoneId.systemDefault()) { reminder, release ->
                val season = release.season ?: return@checkReminders false
                val episode = release.episode ?: return@checkReminders false
                watched[reminder.contentId]?.contains(season to episode) == true
            }
            found = result.due
            result.left
        }
        if (found.isNotEmpty() && profileManager.activeProfileId.value == profile) _due.update { it + found }
    }

    private suspend fun renewDates(profile: Int) {
        val old = Instant.now().minus(DATES_LAST).toEpochMilli()
        read(profile).filter { it.series && it.checkedAt < old }.forEach { reminder ->
            PlayerSessionTracker.isSessionOpen.first { open -> !open }
            val answer = metaRepository.getEpisodeSchedule(reminder.contentType, reminder.contentId)
            if (answer !is EpisodeScheduleResult.Found) return@forEach
            val dates = upcomingReleases(answer.schedule.episodes, Instant.now(), ZoneId.systemDefault())
            edit(profile) { all ->
                all.map {
                    if (it.contentId != reminder.contentId) it
                    else it.copy(upcoming = dates, checkedAt = System.currentTimeMillis())
                }
            }
        }
    }

    private fun reminderOf(meta: Meta) = ReleaseReminder(
        contentId = meta.id,
        contentType = meta.apiType,
        name = meta.name,
        poster = meta.poster,
        series = !meta.isWatchedAsOneItem(),
        upcoming = upcomingReleases(meta, Instant.now(), ZoneId.systemDefault()),
        checkedAt = System.currentTimeMillis()
    )

    private fun read(profile: Int): List<ReleaseReminder> = synchronized(lock) {
        prefs.getString(key(profile), null)?.let { saved ->
            runCatching { json.decodeFromString(serializer, saved) }
                .onFailure { Log.w(TAG, "Saved reminders could not be read: ${it.javaClass.simpleName}") }
                .getOrNull()
        }.orEmpty()
    }

    private fun edit(profile: Int, change: (List<ReleaseReminder>) -> List<ReleaseReminder>) {
        synchronized(lock) {
            val before = read(profile)
            val after = change(before)
            if (after == before) return
            prefs.edit().putString(key(profile), json.encodeToString(serializer, after)).apply()
        }
        changes.update { it + 1 }
    }

    private fun key(profile: Int) = "profile_$profile"

    companion object {
        private const val TAG = "ReleaseReminders"
        private const val PREFS = "release_reminders"
        private const val REFRESH_DELAY_MS = 20_000L

        /** Those of a profile that is gone: its number is given to the next one. */
        fun forget(context: Context, profile: Int) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("profile_$profile").apply()
        }
    }
}
