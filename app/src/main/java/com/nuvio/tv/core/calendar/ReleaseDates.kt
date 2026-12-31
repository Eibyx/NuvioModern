package com.nuvio.tv.core.calendar

import com.nuvio.tv.core.util.parseEpisodeReleaseInstant
import com.nuvio.tv.core.util.tr
import com.nuvio.tv.domain.model.CalendarEpisode
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.isWatchedAsOneItem
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** How many of the next episodes are kept: a season that is written week by week fits. */
private const val KEPT_RELEASES = 30

/** The kinds TMDB gives to the date a movie can be watched at home: digital, on disc and on TV. */
private val HOME_RELEASE_TYPES = 4..6

/** Something that has not come out yet: an episode, or the movie itself when it has no numbers. */
@Serializable
data class UpcomingRelease(
    val released: String,
    val season: Int? = null,
    val episode: Int? = null,
    /** A movie that is in cinemas already and will be at home on this date. */
    val home: Boolean = false
) {
    /**
     * When it can be watched here. A date without an hour counts from the midnight of the TV: read
     * as the one of London it would come out the evening before in America.
     */
    fun at(zone: ZoneId): Instant? =
        runCatching { LocalDate.parse(released.trim()).atStartOfDay(zone).toInstant() }.getOrNull()
            ?: parseEpisodeReleaseInstant(released, zone)
}

/** What is left to come out of a title, the nearest first. */
internal fun upcomingReleases(meta: Meta, now: Instant, zone: ZoneId): List<UpcomingRelease> =
    if (meta.isWatchedAsOneItem()) {
        val atHome = meta.releaseDates.asSequence()
            .flatMap { it.releaseDates }
            .filter { it.type in HOME_RELEASE_TYPES }
            .mapNotNull { it.releaseDate }
            .map { UpcomingRelease(it, home = true) }
            .filter { it.at(zone) != null }
            .minByOrNull { it.at(zone)!! }
        val premiere = meta.released?.let { UpcomingRelease(it) }
        listOfNotNull(premiere, atHome).stillToCome(now, zone)
    } else {
        meta.videos.asSequence()
            .filter { (it.season ?: 0) > 0 && it.episode != null }
            .mapNotNull { video -> video.released?.let { UpcomingRelease(it, video.season, video.episode) } }
            .toList()
            .stillToCome(now, zone)
    }

internal fun upcomingReleases(episodes: List<CalendarEpisode>, now: Instant, zone: ZoneId): List<UpcomingRelease> =
    episodes.filter { it.season > 0 }
        .map { UpcomingRelease(it.released, it.season, it.episode) }
        .stillToCome(now, zone)

private fun List<UpcomingRelease>.stillToCome(now: Instant, zone: ZoneId): List<UpcomingRelease> =
    mapNotNull { release -> release.at(zone)?.takeIf { it.isAfter(now) }?.let { release to it } }
        .sortedBy { it.second }
        .map { it.first }
        .distinctBy { Triple(it.season, it.episode, it.home) }
        .take(KEPT_RELEASES)

/** "hoy", "mañana", "el domingo 4 de enero". */
internal fun releaseDay(date: LocalDate, today: LocalDate): String {
    val locale = Locale.forLanguageTag(tr("es", "en"))
    fun written(spanish: String, english: String) = DateTimeFormatter.ofPattern(tr(spanish, english), locale).format(date)
    return when {
        date == today -> tr("hoy", "today")
        ChronoUnit.DAYS.between(today, date) == 1L -> tr("mañana", "tomorrow")
        date.year == today.year || ChronoUnit.DAYS.between(today, date) in 0..60 ->
            written("'el' EEEE d 'de' MMMM", "'on' EEEE, MMMM d")
        else -> written("'el' d 'de' MMMM 'de' yyyy", "'on' MMMM d, yyyy")
    }
}

/** The line of the title page: what comes out next and when. */
internal fun releaseLine(next: UpcomingRelease, now: Instant, zone: ZoneId): String? {
    val at = next.at(zone) ?: return null
    val day = releaseDay(at.atZone(zone).toLocalDate(), now.atZone(zone).toLocalDate())
    return when {
        next.season != null && next.episode != null -> tr(
            "Temporada ${next.season}, episodio ${next.episode}: sale $day",
            "Season ${next.season}, episode ${next.episode}: out $day"
        )
        next.home -> tr("Para ver en casa: sale $day", "To watch at home: out $day")
        else -> tr("Se estrena $day", "Premieres $day")
    }
}
