package com.example.stocktracker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

class RealizedCalendarTest {
    @Test fun weekendsUseFridayAcrossMonthAndYearBoundaries() {
        val friday = LocalDate.of(2021, 12, 31)
        val selection = RealizedSelection()
        for (offset in 0L..2L) {
            val today = friday.plusDays(offset)
            assertEquals(friday, selection.selectedDay(today))
            val range = selection.range(today) as RealizedRange.Day
            assertEquals(friday.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(), range.dateMillis)
        }
        val monday = friday.plusDays(3)
        assertEquals(monday, selection.selectedDay(monday))
        val shortcut = selection.copy(calendarMonth = YearMonth.of(2021, 10))
            .selectDay(latestWeekday(LocalDate.of(2022, 1, 2)))
        assertEquals(YearMonth.of(2021, 12), shortcut.calendarMonth)
        assertEquals(friday, shortcut.selectedDay(monday))
    }

    @Test fun switchingGranularityKeepsEachSelectedPeriod() {
        val today = LocalDate.of(2026, 12, 12)
        val day = LocalDate.of(2026, 10, 15)
        val selection = RealizedSelection(
            month = RealizedRange.Month(2026, 8),
            year = RealizedRange.Year(2025)
        ).selectDay(day)
        val monthly = selection.copy(granularity = RealizedGranularity.MONTH)
        val yearly = monthly.copy(granularity = RealizedGranularity.YEAR)
        assertEquals(RealizedRange.Month(2026, 8), monthly.range(today))
        assertEquals(RealizedRange.Year(2025), yearly.range(today))
        assertEquals(selection, yearly.copy(granularity = RealizedGranularity.DAY))
    }

    @Test fun weekdayRowsStayAlignedAcrossLeapYearsAndWeekendMonthStarts() {
        for (year in 2024..2026) for (number in 1..12) {
            val month = YearMonth.of(year, number)
            val weeks = realizedCalendarWeeks(month, month.atEndOfMonth())
            val expected = (1..month.lengthOfMonth()).map(month::atDay).filter { it.dayOfWeek.value <= 5 }
            assertEquals(expected, weeks.flatten().filterNotNull())
            weeks.forEach { week ->
                assertEquals(5, week.size)
                assertTrue(week.any { it != null })
                week.forEachIndexed { index, date ->
                    if (date != null) assertEquals(index + 1, date.dayOfWeek.value)
                }
            }
        }
    }

    @Test fun futureDaysAreBlankAndEmptyWeeksAreOmitted() {
        val month = YearMonth.of(2026, 12)
        val weeks = realizedCalendarWeeks(month, month.atDay(9))
        assertEquals(2, weeks.size)
        assertEquals(listOf(null, 1, 2, 3, 4), weeks.first().map { it?.dayOfMonth })
        assertEquals(listOf(7, 8, 9, null, null), weeks.last().map { it?.dayOfMonth })
        assertTrue(realizedCalendarWeeks(YearMonth.of(2026, 8), LocalDate.of(2026, 8, 2)).isEmpty())
    }
}
