package me.manga.kira.source.contracts

/**
 * Platform-neutral execution surface shared by mobile runtime and backend previews.
 */
public interface SourceEngine {
    public val api: String

    public suspend fun home(page: Int): SourceEngineResult<List<SourceListItem>>

    public suspend fun featured(page: Int): SourceEngineResult<List<SourceFeaturedItem>>

    public suspend fun search(
        query: String,
        page: Int,
        filters: SourceFilterSelections = SourceFilterSelections.EMPTY,
    ): SourceEngineResult<List<SourceListItem>>

    public suspend fun details(manga: SourceMangaRef): SourceEngineResult<SourceDetails>

    public suspend fun pages(
        manga: SourceMangaRef,
        chapter: SourceChapter,
    ): SourceEngineResult<List<SourcePage>>
}
