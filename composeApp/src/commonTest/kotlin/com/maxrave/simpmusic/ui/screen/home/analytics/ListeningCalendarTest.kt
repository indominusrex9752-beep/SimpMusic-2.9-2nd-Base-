package com.maxrave.simpmusic.ui.screen.home.analytics

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class ListeningCalendarTest {
    @Test
    fun `the first column starts on the Monday of the week holding 1 January`() {
        // 1 January 2026 is a Thursday.
        assertEquals(LocalDate(2025, 12, 29), calendarStart(2026))
        assertEquals(LocalDate(2024, 1, 1), calendarStart(2024))
    }

    @Test
    fun `a week is one column, from Monday to Sunday`() {
        val start = calendarStart(2026)
        assertEquals(0, calendarColumn(start, LocalDate(2026, 1, 4)))
        assertEquals(1, calendarColumn(start, LocalDate(2026, 1, 5)))
        assertEquals(52, calendarColumn(start, LocalDate(2026, 12, 31)))
    }

    @Test
    fun `shades follow the quartiles of the days that had a play`() {
        val level = calendarLevels(listOf(1, 2, 3, 4, 5, 6, 7, 8, 9))
        assertEquals(listOf(0, 1, 2, 3, 4), listOf(0, 2, 5, 7, 9).map(level))
    }

    @Test
    fun `a year with no play is all empty`() {
        assertEquals(0, calendarLevels(emptyList())(12))
    }
    @Test
    fun `current streak includes today or falls back to yesterday`() {
        val today = LocalDate(2026, 12, 25)
        val plays = mapOf(LocalDate(2026, 12, 22) to 3, LocalDate(2026, 12, 23) to 1, LocalDate(2026, 12, 24) to 2)
        assertEquals(ListeningStreaks(3, 3), listeningStreaks(2026, plays, today))
        assertEquals(ListeningStreaks(4, 4), listeningStreaks(2026, plays + (today to 1), today))
    }

    @Test
    fun `longest streak breaks on an inactive day and current streak resets after a gap`() {
        val today = LocalDate(2026, 12, 25)
        val plays = mapOf(
            LocalDate(2026, 12, 1) to 1, LocalDate(2026, 12, 2) to 1,
            LocalDate(2026, 12, 3) to 1, LocalDate(2026, 12, 5) to 1,
            LocalDate(2026, 12, 24) to 1,
        )
        assertEquals(ListeningStreaks(1, 3), listeningStreaks(2026, plays, today))
    }

    @Test
    fun `no activity gives zero streaks and past years have no current streak`() {
        val today = LocalDate(2026, 12, 25)
        assertEquals(ListeningStreaks(0, 0), listeningStreaks(2026, emptyMap(), today))
        val oldYear = mapOf(LocalDate(2025, 12, 30) to 1, LocalDate(2025, 12, 31) to 1)
        assertEquals(ListeningStreaks(0, 2), listeningStreaks(2025, oldYear, today))
    }
}
