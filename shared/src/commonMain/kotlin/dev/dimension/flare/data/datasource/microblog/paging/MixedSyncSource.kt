package dev.dimension.flare.data.datasource.microblog.paging

import dev.dimension.flare.ui.model.UiTimelineV2

internal data class SyncFetchResult(
    val data: List<UiTimelineV2> = emptyList(),
    val nextKey: String? = null,
    val previousKey: String? = null,
    val continuationFailure: Throwable? = null,
    val sourceFailures: List<Throwable> = emptyList(),
    val sourceHeads: Map<String, List<String>> = emptyMap(),
    val refreshedSources: Set<String> = emptySet(),
    val refreshedRecommendations: Set<String> = emptySet(),
)

internal data class MixedFetchOptions(
    val cachedItemKeys: suspend (List<UiTimelineV2>) -> Set<String> = { emptySet() },
    val refreshWithoutGap: Set<String> = emptySet(),
    val publishAll: Boolean = false,
    val boundary: Map<String, List<String>> = emptyMap(),
    val canPublish: suspend (UiTimelineV2) -> Boolean = { true },
)

internal interface MixedSyncSource {
    val ordersByTime: Boolean

    suspend fun fetchSyncPage(
        pageSize: Int,
        request: PagingRequest,
        options: MixedFetchOptions,
    ): SyncFetchResult

    fun continuationIdentity(cursor: String): String

    fun splitContinuation(
        nextKey: String?,
        boundarySources: Set<String>,
    ): Pair<String?, String?>

    fun mergeTailContinuation(
        previous: String?,
        updates: String?,
        refreshedRecommendations: Set<String> = emptySet(),
        preserveRecommendations: Boolean = false,
    ): String?

    fun drainPendingSync(nextKey: String): SyncFetchResult

    suspend fun sortId(item: UiTimelineV2): Long?
}

internal fun PagingResult<UiTimelineV2>.toSyncFetchResult(): SyncFetchResult =
    SyncFetchResult(
        data = data,
        nextKey = nextKey,
        previousKey = previousKey,
        continuationFailure = continuationFailure,
        sourceFailures = sourceFailures,
        sourceHeads = sourceHeads,
        refreshedSources = refreshedSources,
        refreshedRecommendations = refreshedRecommendations,
    )

internal fun SyncFetchResult.toPagingResult(): PagingResult<UiTimelineV2> =
    PagingResult(
        data = data,
        nextKey = nextKey,
        previousKey = previousKey,
        continuationFailure = continuationFailure,
        sourceFailures = sourceFailures,
        sourceHeads = sourceHeads,
        refreshedSources = refreshedSources,
        refreshedRecommendations = refreshedRecommendations,
    )
