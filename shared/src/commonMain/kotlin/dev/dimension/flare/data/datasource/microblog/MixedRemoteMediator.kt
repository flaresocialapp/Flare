package dev.dimension.flare.data.datasource.microblog

import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.cache.model.DbStatus
import dev.dimension.flare.data.datasource.microblog.paging.CacheableRemoteLoader
import dev.dimension.flare.data.datasource.microblog.paging.ItemAccessObserver
import dev.dimension.flare.data.datasource.microblog.paging.MixedFetchOptions
import dev.dimension.flare.data.datasource.microblog.paging.MixedSyncSource
import dev.dimension.flare.data.datasource.microblog.paging.PagingRequest
import dev.dimension.flare.data.datasource.microblog.paging.PagingResult
import dev.dimension.flare.data.datasource.microblog.paging.SyncFetchResult
import dev.dimension.flare.data.model.tab.TimelineMergePolicy
import dev.dimension.flare.model.DbAccountType
import dev.dimension.flare.ui.model.UiTimelineV2

/** The outer mediator commits the complete continuation together with its visible page. */
internal class MixedRemoteMediator(
    private val database: CacheDatabase,
    private val mediators: List<CacheableRemoteLoader<UiTimelineV2>>,
    private val mergePolicy: TimelineMergePolicy = TimelineMergePolicy.TimePerPage,
) : CacheableRemoteLoader<UiTimelineV2>,
    MixedSyncSource,
    ItemAccessObserver {
    private val syncPageLoader: MixedTimelinePageLoader by lazy { pageLoader() }

    override val pagingKey: String by lazy { "mixed-v2/" + syncPageLoader.pagingKey }
    override val ordersByTime: Boolean
        get() = syncPageLoader.ordersByTime

    internal fun pageLoader(): MixedTimelinePageLoader =
        MixedTimelinePageLoader(
            mediators.map { if (it is MixedRemoteMediator) it.pageLoader() else it },
            mergePolicy,
        )

    override suspend fun load(
        pageSize: Int,
        request: PagingRequest,
    ): PagingResult<UiTimelineV2> {
        val seenByStatusId = if (request is PagingRequest.Append) mutableMapOf<String, Boolean>() else null
        val prefetchExclude: suspend (List<UiTimelineV2>) -> Unit =
            if (seenByStatusId == null) {
                {}
            } else {
                { items ->
                    val uncachedIds =
                        items
                            .map { DbStatus.createId(it.accountType as DbAccountType, it.statusKey) }
                            .distinct()
                            .filter { it !in seenByStatusId }
                    if (uncachedIds.isNotEmpty()) {
                        val existing =
                            database
                                .pagingTimelineDao()
                                .getExistingStatusOrInlineParentIds(pagingKey, uncachedIds)
                                .toHashSet()
                        uncachedIds.forEach { statusId ->
                            seenByStatusId[statusId] = statusId in existing
                        }
                    }
                }
            }
        return MixedTimelinePageLoader(
            mediators.map { if (it is MixedRemoteMediator) it.pageLoader() else it },
            mergePolicy,
            exclude = { item ->
                if (seenByStatusId == null) {
                    false
                } else {
                    val statusId = DbStatus.createId(item.accountType as DbAccountType, item.statusKey)
                    seenByStatusId.getOrPut(statusId) {
                        database
                            .pagingTimelineDao()
                            .getExistingStatusOrInlineParentIds(pagingKey, listOf(statusId))
                            .isNotEmpty()
                    }
                }
            },
            prefetchExclude = prefetchExclude,
        ).load(pageSize, request)
    }

    override suspend fun fetchSyncPage(
        pageSize: Int,
        request: PagingRequest,
        options: MixedFetchOptions,
    ): SyncFetchResult =
        syncPageLoader.loadSyncPage(
            pageSize = pageSize,
            request = request,
            options = options,
        )

    override fun continuationIdentity(cursor: String): String = syncPageLoader.continuationIdentity(cursor)

    override fun splitContinuation(
        nextKey: String?,
        boundarySources: Set<String>,
    ): Pair<String?, String?> = syncPageLoader.splitContinuation(nextKey, boundarySources)

    override fun mergeTailContinuation(
        previous: String?,
        updates: String?,
        refreshedRecommendations: Set<String>,
        preserveRecommendations: Boolean,
    ): String? =
        syncPageLoader.mergeTailContinuation(
            previous,
            updates,
            refreshedRecommendations,
            preserveRecommendations,
        )

    override fun drainPendingSync(nextKey: String): SyncFetchResult = syncPageLoader.drainPendingSync(nextKey)

    override suspend fun sortId(item: UiTimelineV2): Long? =
        if (mergePolicy == TimelineMergePolicy.Time) {
            val tieBreaker = (item.stableItemKey.hashCode().toLong() - Int.MIN_VALUE.toLong()) % 10_000L
            -item.createdAt.value.toEpochMilliseconds() * 10_000L + tieBreaker
        } else {
            null
        }

    override fun onItemAccessed(item: UiTimelineV2) {
        mediators.forEach { mediator ->
            (mediator as? ItemAccessObserver)?.onItemAccessed(item)
        }
    }
}
