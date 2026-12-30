package dev.dimension.flare.data.datasource.microblog.paging

import androidx.paging.ExperimentalPagingApi
import androidx.paging.LoadType
import androidx.paging.PagingState
import dev.dimension.flare.common.BaseRemoteMediator
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.cache.model.DbPagingTimelineWithStatus
import dev.dimension.flare.data.translation.NoopPreTranslationService
import dev.dimension.flare.data.translation.PreTranslationService
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.ui.model.UiTimelineV2

@OptIn(ExperimentalPagingApi::class)
internal class TimelineRemoteMediator(
    private val loader: CacheableRemoteLoader<UiTimelineV2>,
    database: CacheDatabase,
    allowLongText: Boolean,
    private val notifyError: (Throwable) -> Unit = {},
    preTranslationService: PreTranslationService = NoopPreTranslationService,
    refreshOnInitialize: suspend () -> Boolean = { true },
    retainHistory: Boolean? = null,
    accountKeys: Set<MicroBlogKey> = emptySet(),
    refreshSession: HomeTimelineRefreshSessions.Session? = null,
    retainedHome: (suspend () -> TimelineRemoteMediator?)? = null,
    forceInitialRefresh: Boolean = false,
    beforeCommitInTransaction: () -> Unit = {},
    private val ingestPipeline: TimelineIngestPipeline = TimelineIngestPipeline.Default,
    sharedHomeResolver: SharedHomeCacheResolver? = null,
    sharedHomeResolverProvider: (() -> SharedHomeCacheResolver?)? = null,
    onBatchPersisted: ((List<DbPagingTimelineWithStatus>) -> Unit)? = null,
) : BaseRemoteMediator<OffsetFromStartPagingKey, TimelinePageItem>(),
    GapLoader {
    private val batchPersisted: (List<DbPagingTimelineWithStatus>) -> Unit =
        onBatchPersisted ?: preTranslationService.toBatchPersistedCallback(allowLongText)

    internal val syncStrategy: TimelineSyncStrategy =
        when {
            retainHistory != null -> {
                HomeTimelineSyncStrategy(
                    loader = loader,
                    database = database,
                    retainHistory = retainHistory,
                    notifyError = notifyError,
                    refreshOnInitialize = refreshOnInitialize,
                    accountKeys = accountKeys,
                    refreshSession = refreshSession,
                    forceInitialRefresh = forceInitialRefresh,
                    beforeCommitInTransaction = beforeCommitInTransaction,
                    ingestPipeline = ingestPipeline,
                    onBatchPersisted = batchPersisted,
                )
            }

            sharedHomeResolver != null || sharedHomeResolverProvider != null || retainedHome != null -> {
                SharedHomeSyncDelegate(
                    loader = loader,
                    database = database,
                    notifyError = notifyError,
                    refreshOnInitialize = refreshOnInitialize,
                    forceInitialRefresh = forceInitialRefresh,
                    beforeCommitInTransaction = beforeCommitInTransaction,
                    ingestPipeline = ingestPipeline,
                    onBatchPersisted = batchPersisted,
                    sharedHomeResolverProvider = sharedHomeResolverProvider ?: sharedHomeResolver?.let { resolver -> { resolver } },
                    retainedHome = retainedHome,
                )
            }

            else -> {
                StandardTimelineSyncStrategy(
                    loader = loader,
                    database = database,
                    notifyError = notifyError,
                    refreshOnInitialize = refreshOnInitialize,
                    forceInitialRefresh = forceInitialRefresh,
                    ingestPipeline = ingestPipeline,
                    onBatchPersisted = batchPersisted,
                )
            }
        }

    val pagingKey: String
        get() = syncStrategy.pagingKey

    override fun onError(e: Throwable) {
        notifyError(e)
    }

    override suspend fun initialize(): InitializeAction = syncStrategy.initialize()

    override suspend fun doLoad(
        loadType: LoadType,
        state: PagingState<OffsetFromStartPagingKey, TimelinePageItem>,
    ): MediatorResult = syncStrategy.load(loadType, state.config.pageSize)

    override suspend fun loadGap(
        gap: UiTimelineV2.Gap,
        pageSize: Int,
    ): GapLoadResult {
        val gapLoader = syncStrategy as? GapLoader ?: error("Gap loading requires a retained Home timeline")
        return gapLoader.loadGap(gap, pageSize)
    }

    suspend fun timeline(
        pageSize: Int,
        request: PagingRequest,
    ): PagingResult<UiTimelineV2> = loader.loadThroughPipeline(pagingKey, pageSize, request, ingestPipeline, notifyError)
}
