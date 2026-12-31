package com.nuvio.tv.core.calendar

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ReleaseRemindersTest {
    private val lima = ZoneId.of("America/Lima")
    private val now = Instant.parse("2027-01-04T20:00:00Z")
    private val language = Locale.getDefault()

    @Before
    fun spanish() = Locale.setDefault(Locale.forLanguageTag("es-PE"))

    @After
    fun restore() = Locale.setDefault(language)

    private fun series(vararg upcoming: UpcomingRelease) =
        ReleaseReminder("tt1", "series", "Serie", series = true, upcoming = upcoming.toList())

    private fun check(reminder: ReleaseReminder, watched: Boolean = false) =
        checkReminders(listOf(reminder), now, lima) { _, _ -> watched }

    @Test
    fun `an episode is told once and the next ones stay`() {
        val out = UpcomingRelease("2027-01-04T14:30:00Z", 3, 5)
        val next = UpcomingRelease("2027-01-11T14:30:00Z", 3, 6)
        val first = check(series(out, next))
        assertEquals(listOf(out), first.due.single().releases)
        assertEquals(listOf(next), first.left.single().upcoming)
        assertTrue(check(first.left.single()).due.isEmpty())
    }

    @Test
    fun `what was watched or came out long ago is not told`() {
        val out = UpcomingRelease("2027-01-04T14:30:00Z", 3, 5)
        val old = UpcomingRelease("2026-11-04T14:30:00Z", 2, 1)
        assertTrue(check(series(out), watched = true).due.isEmpty())
        val result = check(series(old))
        assertTrue(result.due.isEmpty())
        assertTrue(result.left.single().upcoming.isEmpty())
    }

    @Test
    fun `a movie leaves the list when nothing is left of it, a series does not`() {
        val movie = ReleaseReminder("tt2", "movie", "Película", upcoming = listOf(UpcomingRelease("2027-01-04")))
        assertTrue(check(movie).left.isEmpty())
        assertEquals(1, check(series()).left.size)
    }

    @Test
    fun `a movie in cinemas is told again when it can be watched at home`() {
        val movie = ReleaseReminder(
            "tt2", "movie", "Película",
            upcoming = listOf(UpcomingRelease("2027-01-04"), UpcomingRelease("2027-03-01", home = true))
        )
        val result = check(movie)
        assertEquals(1, result.due.single().releases.size)
        assertTrue(result.left.single().upcoming.single().home)
    }

    @Test
    fun `a date without an hour starts at the midnight of the TV`() {
        assertEquals(Instant.parse("2027-01-05T05:00:00Z"), UpcomingRelease("2027-01-05").at(lima))
        assertTrue(check(series(UpcomingRelease("2027-01-05", 1, 1))).due.isEmpty())
    }

    @Test
    fun `the day is written as it is said`() {
        val today = LocalDate.of(2027, 1, 4)
        assertEquals("hoy", releaseDay(today, today))
        assertEquals("mañana", releaseDay(today.plusDays(1), today))
        assertEquals("el domingo 10 de enero", releaseDay(LocalDate.of(2027, 1, 10), today))
        assertEquals("el 10 de enero de 2028", releaseDay(LocalDate.of(2028, 1, 10), today))
    }

    @Test
    fun `the line of the page names the episode and its day`() {
        assertEquals(
            "Temporada 3, episodio 6: sale el lunes 11 de enero",
            releaseLine(UpcomingRelease("2027-01-11T14:30:00Z", 3, 6), now, lima)
        )
    }
}
