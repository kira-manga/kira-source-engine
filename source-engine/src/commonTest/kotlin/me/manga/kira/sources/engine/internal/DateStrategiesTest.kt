package me.manga.kira.source.engine.internal

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DateStrategiesTest {
    @Test
    fun exposes_exact_supported_strategy_names() {
        assertEquals(setOf("iso", "epoch-seconds", "epoch-millis"), DateStrategies.NAMES)
    }

    @Test
    fun parses_iso_epoch_seconds_and_epoch_millis() {
        assertEquals(LocalDate(2024, 1, 15), DateStrategies.parse("2024-01-15", "iso"))
        assertEquals(LocalDate(2024, 1, 15), DateStrategies.parse("  2024-01-15T10:30:00Z  ", "iso"))
        assertEquals(LocalDate(2024, 2, 29), DateStrategies.parse("2024-02-29T23:59:59+05:00", "iso"))
        assertEquals(LocalDate(2023, 11, 14), DateStrategies.parse("1700000000", "epoch-seconds"))
        assertEquals(LocalDate(2023, 11, 14), DateStrategies.parse("  1700000000000  ", "epoch-millis"))
    }

    @Test
    fun handles_epoch_zero_and_negative_timestamps() {
        assertEquals(LocalDate(1970, 1, 1), DateStrategies.parse("0", "epoch-seconds"))
        assertEquals(LocalDate(1970, 1, 1), DateStrategies.parse("0", "epoch-millis"))
        assertEquals(LocalDate(1969, 12, 31), DateStrategies.parse("-86400", "epoch-seconds"))
        assertEquals(LocalDate(1969, 12, 31), DateStrategies.parse("-86400000", "epoch-millis"))
    }

    @Test
    fun falls_back_to_iso_for_default_strategy_and_rejects_malformed_dates() {
        assertEquals(LocalDate(2025, 6, 1), DateStrategies.parse("2025-06-01", ""))
        assertEquals(LocalDate(2025, 6, 1), DateStrategies.parse("2025-06-01T00:00:00Z", "unknown"))
        assertNull(DateStrategies.parse("", "iso"))
        assertNull(DateStrategies.parse("   ", "iso"))
        assertNull(DateStrategies.parse("2023-02-29", "iso"))
        assertNull(DateStrategies.parse("2024-13-01", "iso"))
        assertNull(DateStrategies.parse("2024-01-32", "iso"))
        assertNull(DateStrategies.parse("yesterday", "iso"))
    }

    @Test
    fun out_of_range_and_malformed_epoch_inputs_return_null() {
        assertNull(DateStrategies.parse(Long.MAX_VALUE.toString(), "epoch-seconds"))
        assertNull(DateStrategies.parse(Long.MIN_VALUE.toString(), "epoch-seconds"))
        assertNull(DateStrategies.parse("100000000000000000", "epoch-seconds"))
        assertNull(DateStrategies.parse("", "epoch-seconds"))
        assertNull(DateStrategies.parse("not-a-number", "epoch-seconds"))
        assertNull(DateStrategies.parse(Long.MAX_VALUE.toString(), "epoch-millis"))
        assertNull(DateStrategies.parse(Long.MIN_VALUE.toString(), "epoch-millis"))
        assertNull(DateStrategies.parse("", "epoch-millis"))
        assertNull(DateStrategies.parse("not-a-number", "epoch-millis"))
    }
}
