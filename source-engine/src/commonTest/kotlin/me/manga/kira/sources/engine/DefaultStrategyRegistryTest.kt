package me.manga.kira.source.engine

import me.manga.kira.source.engine.internal.DateStrategies
import me.manga.kira.source.engine.internal.Transforms
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DefaultStrategyRegistryTest {
    private val registry = DefaultStrategyRegistry()

    @Test
    fun recognizes_all_compiled_transforms_and_rejects_unknown_or_case_mismatched_names() {
        for (name in Transforms.NAMES) {
            assertTrue(registry.hasTransform(name), "Expected transform '$name' to be registered")
        }
        val expectedCore = setOf(
            "trim",
            "lowercase",
            "uppercase",
            "strip-html",
            "clean-html",
            "regex-replace",
            "regex-extract",
            "replace",
            "remove",
            "prepend",
            "append",
            "substring-before",
            "substring-after",
            "default",
            "enum-map",
            "format-number",
            "decimal",
        )
        for (name in expectedCore) {
            assertTrue(registry.hasTransform(name), "Missing core transform '$name'")
        }
        for (unknown in listOf("", " ", "TRIM", "Trim", "eval", "js", "custom-transform")) {
            assertFalse(registry.hasTransform(unknown), "Expected '$unknown' to be rejected")
        }
    }

    @Test
    fun image_strategies_remain_fail_closed_empty_until_compiled_implementations_exist() {
        for (candidate in listOf("", " ", "data-src", "lazy", "abs", "default", "img")) {
            assertFalse(registry.hasImageStrategy(candidate), "Expected image strategy '$candidate' to be rejected")
        }
    }

    @Test
    fun recognizes_all_compiled_date_strategies_and_rejects_unknown_names() {
        for (name in DateStrategies.NAMES) {
            assertTrue(registry.hasDateStrategy(name), "Expected date strategy '$name' to be registered")
        }
        assertTrue(registry.hasDateStrategy("iso"))
        assertTrue(registry.hasDateStrategy("epoch-seconds"))
        assertTrue(registry.hasDateStrategy("epoch-millis"))
        for (unknown in listOf("", " ", "ISO", "relative", "fuzzy", "rfc2822", "epoch")) {
            assertFalse(registry.hasDateStrategy(unknown), "Expected date strategy '$unknown' to be rejected")
        }
    }

    @Test
    fun recognizes_only_page_number_pagination_strategy() {
        assertTrue(registry.hasPagination("page-number"))
        for (unknown in listOf("", " ", "PAGE-NUMBER", "cursor", "offset", "next-link", "page")) {
            assertFalse(registry.hasPagination(unknown), "Expected pagination strategy '$unknown' to be rejected")
        }
    }
}
