package me.manga.kira.source.engine.internal

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DateStrategiesTest {
    @Test
    fun parses_iso_epoch_seconds_and_epoch_millis() {
        assertEquals(LocalDate(2024, 1, 15), DateStrategies.parse("2024-01-15", "iso"))
        assertEquals(LocalDate(2024, 1, 15), DateStrategies.parse("2024-01-15T10:30:00Z", "iso"))
        assertEquals(LocalDate(2023, 11, 14), DateStrategies.parse("1700000000", "epoch-seconds"))
        assertEquals(LocalDate(2023, 11, 14), DateStrategies.parse("1700000000000", "epoch-millis"))
    }

    @Test
    fun out_of_range_epoch_seconds_does_not_overflow_into_a_bogus_date() {
        assertNull(DateStrategies.parse(Long.MAX_VALUE.toString(), "epoch-seconds"))
        assertNull(DateStrategies.parse(Long.MIN_VALUE.toString(), "epoch-seconds"))
        assertNull(DateStrategies.parse("100000000000000000", "epoch-seconds"))
        assertNull(DateStrategies.parse("", "epoch-seconds"))
        assertNull(DateStrategies.parse("not-a-number", "epoch-seconds"))
    }
}
