package me.manga.kira.source.engine.internal

import me.manga.kira.source.contracts.SourceEngineError
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceFilterSelections
import me.manga.kira.source.contracts.model.FilterConditionSpec
import me.manga.kira.source.contracts.model.FilterDefinition
import me.manga.kira.source.contracts.model.FilterOptionSpec
import me.manga.kira.source.contracts.model.FilterRequestSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The deterministic composition rules (CONFIG_DRIVEN_FILTERS_PLAN.md §3), pinned one by one:
 * defaults, omission, encodings, conflicting values, unknown ids/values, visibility, include/
 * exclude pairs, toggles, and the required fail-closed path.
 */
class FilterRequestComposerTest {
    private fun genres(
        encode: String = "csv",
        defaults: List<String> = emptyList(),
        excludeOf: String = "",
        id: String = "genres",
        param: String = "genre",
    ) = FilterDefinition(
        id = id,
        label = id,
        type = "multiselect",
        options = listOf(FilterOptionSpec("action"), FilterOptionSpec("drama"), FilterOptionSpec("isekai")),
        defaults = defaults,
        request = FilterRequestSpec(target = "query", param = param, encode = encode),
        excludeOf = excludeOf,
    )

    private fun sort(default: String = "") =
        FilterDefinition(
            id = "sort",
            label = "Sort",
            type = "select",
            options = listOf(FilterOptionSpec("latest"), FilterOptionSpec("views")),
            default = default,
            request = FilterRequestSpec(target = "query", param = "orderby"),
        )

    private fun selections(vararg pairs: Pair<String, List<String>>) = SourceFilterSelections(mapOf(*pairs))

    private fun composed(
        filters: List<FilterDefinition>,
        selections: SourceFilterSelections = SourceFilterSelections(),
    ): ComposedFilters =
        when (val r = FilterRequestComposer.compose(filters, "search", selections)) {
            is SourceEngineResult.Success -> r.value
            is SourceEngineResult.Failure -> throw AssertionError("expected composition success, got ${r.error}")
        }

    @Test
    fun defaults_apply_when_no_selection_exists_and_selection_overrides_them() {
        val filters = listOf(sort(default = "latest"))
        assertEquals(listOf("orderby" to "latest"), composed(filters).queryPairs)
        assertEquals(
            listOf("orderby" to "views"),
            composed(filters, selections("sort" to listOf("views"))).queryPairs,
        )
    }

    @Test
    fun empty_optional_values_are_omitted_and_omitIfEmpty_false_sends_an_empty_param() {
        assertEquals(emptyList(), composed(listOf(sort())).queryPairs)
        val explicit =
            sort().copy(request = FilterRequestSpec(target = "query", param = "orderby", omitIfEmpty = false))
        assertEquals(listOf("orderby" to ""), composed(listOf(explicit)).queryPairs)
    }

    @Test
    fun csv_repeat_and_single_encodings_are_deterministic() {
        val picked = selections("genres" to listOf("action", "drama"))
        assertEquals(listOf("genre" to "action,drama"), composed(listOf(genres("csv")), picked).queryPairs)
        assertEquals(
            listOf("genre" to "action", "genre" to "drama"),
            composed(listOf(genres("repeat")), picked).queryPairs,
        )
        assertEquals(listOf("genre" to "action"), composed(listOf(genres("single")), picked).queryPairs)
        // custom delimiter
        val piped =
            genres().copy(request = FilterRequestSpec(target = "query", param = "genre", encode = "csv", delimiter = "|"))
        assertEquals(listOf("genre" to "action|drama"), composed(listOf(piped), picked).queryPairs)
    }

    @Test
    fun multiselect_values_are_reordered_to_option_declaration_order_and_deduplicated() {
        val picked = selections("genres" to listOf("isekai", "action", "isekai"))
        assertEquals(listOf("genre" to "action,isekai"), composed(listOf(genres("csv")), picked).queryPairs)
    }

    @Test
    fun conflicting_select_values_resolve_to_the_first_by_option_order() {
        val picked = selections("sort" to listOf("views", "latest"))
        assertEquals(listOf("orderby" to "latest"), composed(listOf(sort()), picked).queryPairs)
    }

    @Test
    fun unknown_selection_ids_and_unknown_option_values_are_dropped() {
        val picked =
            selections(
                "ghost" to listOf("boo"),
                "genres" to listOf("action", "not-a-genre"),
            )
        assertEquals(listOf("genre" to "action"), composed(listOf(genres("csv")), picked).queryPairs)
    }

    @Test
    fun toggle_maps_to_declared_true_false_values_and_empty_false_value_is_omitted() {
        val adult =
            FilterDefinition(
                id = "adult",
                label = "Adult",
                type = "toggle",
                request = FilterRequestSpec(target = "query", param = "adult", trueValue = "1", falseValue = "0"),
            )
        assertEquals(listOf("adult" to "1"), composed(listOf(adult), selections("adult" to listOf("true"))).queryPairs)
        assertEquals(listOf("adult" to "0"), composed(listOf(adult), selections("adult" to listOf("false"))).queryPairs)
        // unset + no default = off
        assertEquals(listOf("adult" to "0"), composed(listOf(adult)).queryPairs)
        // falseValue "" ⇒ the off state vanishes from the request
        val quiet = adult.copy(request = FilterRequestSpec(target = "query", param = "adult", trueValue = "1"))
        assertEquals(emptyList(), composed(listOf(quiet)).queryPairs)
    }

    @Test
    fun number_and_text_values_pass_through_and_non_numeric_input_is_dropped() {
        val rating =
            FilterDefinition(
                id = "min_rating",
                label = "Min rating",
                type = "number",
                request = FilterRequestSpec(target = "query", param = "min_rating"),
            )
        val author =
            FilterDefinition(
                id = "author",
                label = "Author",
                type = "text",
                request = FilterRequestSpec(target = "query", param = "author"),
            )
        val result =
            composed(
                listOf(rating, author),
                selections("min_rating" to listOf("4.5"), "author" to listOf("oda")),
            )
        assertEquals(listOf("min_rating" to "4.5", "author" to "oda"), result.queryPairs)
        for (invalid in listOf("high", "NaN", "Infinity", "-Infinity")) {
            assertEquals(emptyList(), composed(listOf(rating), selections("min_rating" to listOf(invalid))).queryPairs)
        }
    }

    @Test
    fun hidden_filters_contribute_nothing_and_visibility_follows_logical_values() {
        // `demographic` is only visible when the `adult` toggle is ON — condition values are the
        // LOGICAL "true"/"false", independent of the toggle's wire encoding ("1"/"0").
        val adult =
            FilterDefinition(
                id = "adult",
                label = "Adult",
                type = "toggle",
                request = FilterRequestSpec(target = "query", param = "adult", trueValue = "1", falseValue = "0"),
            )
        val demographic =
            FilterDefinition(
                id = "demographic",
                label = "Demographic",
                type = "select",
                options = listOf(FilterOptionSpec("seinen")),
                default = "seinen",
                request = FilterRequestSpec(target = "query", param = "demo"),
                visibleWhen = listOf(FilterConditionSpec(filter = "adult", anyOf = listOf("true"))),
            )
        assertEquals(
            listOf("adult" to "0"),
            composed(listOf(adult, demographic)).queryPairs,
        )
        assertEquals(
            listOf("adult" to "1", "demo" to "seinen"),
            composed(listOf(adult, demographic), selections("adult" to listOf("true"))).queryPairs,
        )
    }

    @Test
    fun exclude_pairs_drop_values_selected_on_the_include_side() {
        val include = genres("csv")
        val exclude = genres("csv", id = "excluded_genres", param = "exclude", excludeOf = "genres")
        val result =
            composed(
                listOf(include, exclude),
                selections(
                    "genres" to listOf("action"),
                    "excluded_genres" to listOf("action", "drama"),
                ),
            )
        // include wins: "action" survives only on the include side.
        assertEquals(listOf("genre" to "action", "exclude" to "drama"), result.queryPairs)
    }

    @Test
    fun a_required_filter_resolving_empty_fails_closed() {
        val required = sort().copy(required = true) // no default, no selection
        val result = FilterRequestComposer.compose(listOf(required), "search", SourceFilterSelections())
        val failure = result as? SourceEngineResult.Failure ?: throw AssertionError("expected failure, got $result")
        assertEquals(SourceEngineError.Required("filter:sort"), failure.error)
    }

    @Test
    fun form_header_path_and_body_json_targets_route_to_their_sections() {
        val filters =
            listOf(
                sort(default = "latest").copy(request = FilterRequestSpec(target = "form", param = "vars[meta_key]")),
                FilterDefinition(
                    id = "lang",
                    label = "Language",
                    type = "select",
                    options = listOf(FilterOptionSpec("en")),
                    default = "en",
                    request = FilterRequestSpec(target = "header", param = "X-Lang"),
                ),
                FilterDefinition(
                    id = "section",
                    label = "Section",
                    type = "select",
                    options = listOf(FilterOptionSpec("man ga")),
                    default = "man ga",
                    request = FilterRequestSpec(target = "path", param = "section_seg"),
                ),
                genres("json-array").copy(
                    defaults = listOf("action", "drama"),
                    request = FilterRequestSpec(target = "body-json", param = "genres_json", encode = "json-array"),
                ),
            )
        val result = composed(filters)
        assertEquals(listOf("vars[meta_key]" to "latest"), result.formEntries)
        assertEquals(mapOf("X-Lang" to "en"), result.headerEntries)
        // path values are percent-encoded into pathTemplateVars; body-json values stay isolated in jsonTemplateVars.
        assertEquals("man%20ga", result.pathTemplateVars["section_seg"])
        assertEquals(null, result.pathTemplateVars["genres_json"])
        assertEquals("""["action","drama"]""", result.jsonTemplateVars["genres_json"])
        assertEquals(null, result.jsonTemplateVars["section_seg"])
    }

    @Test
    fun body_json_scalar_is_json_escaped_and_empty_array_expands_deterministically() {
        val name =
            FilterDefinition(
                id = "name",
                label = "Name",
                type = "text",
                request = FilterRequestSpec(target = "body-json", param = "name_json"),
            )
        val quoted = composed(listOf(name), selections("name" to listOf("he said \"hi\"")))
        assertEquals("he said \\\"hi\\\"", quoted.jsonTemplateVars["name_json"])
        assertEquals(emptyMap(), quoted.pathTemplateVars)
        // empty json-array hole expands to [] (a template hole cannot be omitted)
        val emptyArray =
            genres("json-array").copy(request = FilterRequestSpec(target = "body-json", param = "g", encode = "json-array"))
        assertEquals("[]", composed(listOf(emptyArray)).jsonTemplateVars["g"])
    }

    @Test
    fun filters_not_applying_to_the_verb_are_ignored() {
        val searchOnly = sort(default = "latest")
        val result = FilterRequestComposer.compose(listOf(searchOnly), "home", SourceFilterSelections())
        assertEquals(ComposedFilters.EMPTY, (result as SourceEngineResult.Success).value)
    }

    @Test
    fun append_query_pairs_percent_encodes_names_and_values_with_url_join_awareness() {
        val appended =
            FilterRequestComposer.appendQueryPairs(
                "https://x.test/s?q=one%20piece",
                listOf("genre[]" to "action", "genre[]" to "sci fi"),
            )
        assertEquals("https://x.test/s?q=one%20piece&genre%5B%5D=action&genre%5B%5D=sci%20fi", appended)
        val fresh = FilterRequestComposer.appendQueryPairs("https://x.test/browse", listOf("orderby" to "latest"))
        assertEquals("https://x.test/browse?orderby=latest", fresh)
        assertEquals("https://x.test/plain", FilterRequestComposer.appendQueryPairs("https://x.test/plain", emptyList()))
        assertEquals(
            "https://x.test/browse?orderby=latest#results",
            FilterRequestComposer.appendQueryPairs("https://x.test/browse#results", listOf("orderby" to "latest")),
        )
        assertEquals(
            "https://x.test/s?q=a&orderby=latest#top",
            FilterRequestComposer.appendQueryPairs("https://x.test/s?q=a#top", listOf("orderby" to "latest")),
        )
        assertEquals(
            "https://x.test/browse?orderby=latest#frag?withQuestion",
            FilterRequestComposer.appendQueryPairs("https://x.test/browse#frag?withQuestion", listOf("orderby" to "latest")),
        )
    }

    @Test
    fun declaration_order_is_preserved_across_targets() {
        val filters =
            listOf(
                sort(default = "latest"),
                genres("repeat", defaults = listOf("action", "drama"), param = "genre[]"),
                FilterDefinition(
                    id = "status",
                    label = "Status",
                    type = "select",
                    options = listOf(FilterOptionSpec("ongoing")),
                    default = "ongoing",
                    request = FilterRequestSpec(target = "query", param = "status"),
                ),
            )
        val pairs = composed(filters).queryPairs
        assertEquals(
            listOf("orderby" to "latest", "genre[]" to "action", "genre[]" to "drama", "status" to "ongoing"),
            pairs,
        )
        assertTrue(pairs == pairs.sortedBy { p -> filters.indexOfFirst { it.request.param == p.first } })
    }

    @Test
    fun header_target_rejects_crlf_and_ascii_control_characters() {
        val textHeader =
            FilterDefinition(
                id = "lang",
                label = "Language",
                type = "text",
                request = FilterRequestSpec(target = "header", param = "X-Lang"),
            )
        val forbiddenValues =
            listOf(
                "en\r\nX-Injected: evil",
                "en\nX-Injected: evil",
                "en\rX-Injected: evil",
                "en\u0000evil",
                "en\tevil",
                "en\u001Fevil",
                "en\u007Fevil",
                "en\u0080evil",
                "en\u0085evil",
                "en\u009Fevil",
                "en\u00E9evil",
            )
        for (bad in forbiddenValues) {
            val result = FilterRequestComposer.compose(listOf(textHeader), "search", selections("lang" to listOf(bad)))
            assertEquals(SourceEngineResult.Failure(SourceEngineError.InvalidResponse), result)
        }
        val badHeaderName = textHeader.copy(request = FilterRequestSpec(target = "header", param = "X Bad"))
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            FilterRequestComposer.compose(listOf(badHeaderName), "search", selections("lang" to listOf("en"))),
        )
        val badEmptyHeaderName = textHeader.copy(request = FilterRequestSpec(target = "header", param = "X\r\nBad", omitIfEmpty = false))
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            FilterRequestComposer.compose(listOf(badEmptyHeaderName), "search", SourceFilterSelections()),
        )
        // Printable ASCII (including ordinary spaces) remains allowed.
        val valid = composed(listOf(textHeader), selections("lang" to listOf("en-US, en;q=0.9")))
        assertEquals(mapOf("X-Lang" to "en-US, en;q=0.9"), valid.headerEntries)

        // Control characters introduced via CSV delimiter or toggle wire value are also rejected.
        val csvWithCrLfDelimiter =
            genres("csv", defaults = listOf("action", "drama")).copy(
                request = FilterRequestSpec(target = "header", param = "X-Genres", encode = "csv", delimiter = "\r\n"),
            )
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            FilterRequestComposer.compose(listOf(csvWithCrLfDelimiter), "search", SourceFilterSelections()),
        )

        val toggleWithLf =
            FilterDefinition(
                id = "mode",
                label = "Mode",
                type = "toggle",
                default = "true",
                request = FilterRequestSpec(target = "header", param = "X-Mode", trueValue = "on\nX-Bad: 1"),
            )
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            FilterRequestComposer.compose(listOf(toggleWithLf), "search", SourceFilterSelections()),
        )
    }

    @Test
    fun header_target_deduplicates_same_name_case_insensitively() {
        val first =
            FilterDefinition(
                id = "lang_primary",
                label = "Primary",
                type = "text",
                default = "en",
                request = FilterRequestSpec(target = "header", param = "X-Lang"),
            )
        val second =
            FilterDefinition(
                id = "lang_override",
                label = "Override",
                type = "text",
                default = "ar",
                request = FilterRequestSpec(target = "header", param = "x-lang"),
            )
        val result = composed(listOf(first, second))
        assertEquals(mapOf("x-lang" to "ar"), result.headerEntries)
    }

    @Test
    fun transitive_visibleWhen_and_cycles_are_evaluated_safely() {
        val a =
            FilterDefinition(
                id = "a",
                label = "A",
                type = "toggle",
                default = "false",
                request = FilterRequestSpec(target = "query", param = "a", trueValue = "1"),
            )
        val b =
            selectFilter("b", default = "x", visibleWhen = listOf(FilterConditionSpec("a", listOf("true"))))
        val c =
            selectFilter("c", default = "y", visibleWhen = listOf(FilterConditionSpec("b", listOf("x"))))

        // When A is off, B is hidden (despite default "x"), so C MUST also be hidden.
        assertEquals(emptyList(), composed(listOf(a, b, c)).queryPairs)
        // When A is on, B and C both become visible.
        assertEquals(
            listOf("a" to "1", "b" to "x", "c" to "y"),
            composed(listOf(a, b, c), selections("a" to listOf("true"))).queryPairs,
        )

        // Unvalidated visibility cycles terminate safely with both filters hidden.
        val cycleA = selectFilter("ca", default = "x", visibleWhen = listOf(FilterConditionSpec("cb", listOf("y"))))
        val cycleB = selectFilter("cb", default = "y", visibleWhen = listOf(FilterConditionSpec("ca", listOf("x"))))
        assertEquals(emptyList(), composed(listOf(cycleA, cycleB)).queryPairs)
    }

    @Test
    fun excludeOf_only_subtracts_when_include_counterpart_is_visible() {
        val mode =
            FilterDefinition(
                id = "mode",
                label = "Mode",
                type = "toggle",
                default = "false",
                request = FilterRequestSpec(target = "query", param = "mode", trueValue = "1"),
            )
        val include =
            genres("csv", defaults = listOf("action")).copy(
                visibleWhen = listOf(FilterConditionSpec("mode", listOf("true"))),
            )
        val exclude = genres("csv", id = "excluded_genres", param = "exclude", excludeOf = "genres")

        // Include is hidden -> its default "action" does NOT strip "action" from exclude.
        val hiddenResult =
            composed(
                listOf(mode, include, exclude),
                selections("excluded_genres" to listOf("action", "drama")),
            )
        assertEquals(listOf("exclude" to "action,drama"), hiddenResult.queryPairs)

        // Include is visible -> "action" is stripped from exclude.
        val visibleResult =
            composed(
                listOf(mode, include, exclude),
                selections("mode" to listOf("true"), "excluded_genres" to listOf("action", "drama")),
            )
        assertEquals(listOf("mode" to "1", "genre" to "action", "exclude" to "drama"), visibleResult.queryPairs)
    }

    @Test
    fun hidden_body_json_filters_populate_deterministic_empty_placeholders() {
        val mode =
            FilterDefinition(
                id = "mode",
                label = "Mode",
                type = "toggle",
                default = "false",
                request = FilterRequestSpec(target = "query", param = "mode", trueValue = "1"),
            )
        val hiddenArray =
            genres("json-array", defaults = listOf("action")).copy(
                request = FilterRequestSpec(target = "body-json", param = "genres_json", encode = "json-array"),
                visibleWhen = listOf(FilterConditionSpec("mode", listOf("true"))),
            )
        val hiddenScalar =
            FilterDefinition(
                id = "author",
                label = "Author",
                type = "text",
                default = "oda",
                request = FilterRequestSpec(target = "body-json", param = "author_json", encode = "single"),
                visibleWhen = listOf(FilterConditionSpec("mode", listOf("true"))),
            )
        val result = composed(listOf(mode, hiddenArray, hiddenScalar))
        assertEquals("[]", result.jsonTemplateVars["genres_json"])
        assertEquals("", result.jsonTemplateVars["author_json"])
        assertEquals(emptyMap(), result.pathTemplateVars)
    }

    @Test
    fun path_target_rejects_dot_segments_unsafe_delimiters_encodes_non_pchar_delimiter_and_honors_single() {
        val textPath =
            FilterDefinition(
                id = "seg",
                label = "Segment",
                type = "text",
                default = "all",
                request = FilterRequestSpec(target = "path", param = "seg"),
            )
        for (dot in listOf(".", "..")) {
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
                FilterRequestComposer.compose(listOf(textPath), "search", selections("seg" to listOf(dot))),
            )
        }

        val csvPathDot =
            FilterDefinition(
                id = "tags",
                label = "Tags",
                type = "multiselect",
                options = listOf(FilterOptionSpec("action"), FilterOptionSpec("..")),
                defaults = listOf("action", ".."),
                request = FilterRequestSpec(target = "path", param = "tags_seg", encode = "csv"),
            )
        assertEquals(
            SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
            FilterRequestComposer.compose(listOf(csvPathDot), "search", SourceFilterSelections()),
        )

        // Unsafe delimiters fail closed even on unvalidated configs.
        for (badDelimiter in listOf("/", "?", "#", "@", "\\", "%", " ", "\n")) {
            val badPath =
                genres("csv", defaults = listOf("action", "drama")).copy(
                    request = FilterRequestSpec(target = "path", param = "g_seg", encode = "csv", delimiter = badDelimiter),
                )
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
                FilterRequestComposer.compose(listOf(badPath), "search", SourceFilterSelections()),
                "delimiter=$badDelimiter",
            )
        }

        // Safe non-pchar delimiter like '|' is percent-encoded; ',' stays literal.
        val pipedPath =
            genres("csv", defaults = listOf("action", "drama")).copy(
                request = FilterRequestSpec(target = "path", param = "g_seg", encode = "csv", delimiter = "|"),
            )
        assertEquals("action%7Cdrama", composed(listOf(pipedPath)).pathTemplateVars["g_seg"])

        val commaPath =
            genres("csv", defaults = listOf("action", "drama")).copy(
                request = FilterRequestSpec(target = "path", param = "g_seg", encode = "csv", delimiter = ","),
            )
        assertEquals("action,drama", composed(listOf(commaPath)).pathTemplateVars["g_seg"])

        // Multiselect with encode="single" emits only the first selected option.
        val singleMultiPath =
            genres("single", defaults = listOf("action", "drama")).copy(
                request = FilterRequestSpec(target = "path", param = "g_seg", encode = "single"),
            )
        assertEquals("action", composed(listOf(singleMultiPath)).pathTemplateVars["g_seg"])
    }

    @Test
    fun header_target_runtime_rejects_forbidden_and_sensitive_header_names() {
        val blockedNames =
            listOf(
                "Cookie",
                "Set-Cookie",
                "Proxy-Authorization",
                "Host",
                "Content-Length",
                "Transfer-Encoding",
                "Connection",
                "Keep-Alive",
                "Proxy-Connection",
                "TE",
                "Trailer",
                "Upgrade",
                "Expect",
                "Authorization",
                "X-Api-Key",
                "Api-Key",
                "X-Auth-Token",
                "X-Client-Secret",
                "X-User-Password",
            )
        for (name in blockedNames) {
            val nonEmpty =
                FilterDefinition(
                    id = "h",
                    label = "H",
                    type = "text",
                    default = "value",
                    request = FilterRequestSpec(target = "header", param = name),
                )
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
                FilterRequestComposer.compose(listOf(nonEmpty), "search", SourceFilterSelections()),
                "nonEmpty name=$name",
            )
            val emptyExplicit =
                nonEmpty.copy(
                    default = "",
                    request = FilterRequestSpec(target = "header", param = name, omitIfEmpty = false),
                )
            assertEquals(
                SourceEngineResult.Failure(SourceEngineError.InvalidResponse),
                FilterRequestComposer.compose(listOf(emptyExplicit), "search", SourceFilterSelections()),
                "emptyExplicit name=$name",
            )
        }
    }

    private fun selectFilter(
        id: String,
        default: String,
        visibleWhen: List<FilterConditionSpec>,
    ) = FilterDefinition(
        id = id,
        label = id,
        type = "select",
        options = listOf(FilterOptionSpec(default)),
        default = default,
        request = FilterRequestSpec(target = "query", param = id),
        visibleWhen = visibleWhen,
    )
}
