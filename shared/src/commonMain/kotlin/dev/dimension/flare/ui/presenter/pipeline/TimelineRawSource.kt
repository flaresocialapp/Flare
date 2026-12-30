@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.dimension.flare.ui.presenter.pipeline

import androidx.paging.ExperimentalPagingApi
import androidx.paging.LoadState
import androidx.paging.LoadType
import androidx.paging.Pager
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.RemoteMediator
import androidx.paging.cachedIn
import dev.dimension.flare.common.InAppNotification
import dev.dimension.flare.common.Message
import dev.dimension.flare.common.PlatformDispatchers
import dev.dimension.flare.common.emptyFlow
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.datasource.microblog.offsetPagingConfig
import dev.dimension.flare.data.datasource.microblog.paging.CacheableRemoteLoader
import dev.dimension.flare.data.datasource.microblog.paging.GapLoader
import dev.dimension.flare.data.datasource.microblog.paging.HomeTimelineRefreshSessions
import dev.dimension.flare.data.datasource.microblog.paging.InitialPageLoad
import dev.dimension.flare.data.datasource.microblog.paging.NotSupportRemoteLoader
import dev.dimension.flare.data.datasource.microblog.paging.OffsetFromStartPageLoader
import dev.dimension.flare.data.datasource.microblog.paging.OffsetFromStartPagingKey
import dev.dimension.flare.data.datasource.microblog.paging.OffsetFromStartPagingSource
import dev.dimension.flare.data.datasource.microblog.paging.PageInvalidationSubscription
import dev.dimension.flare.data.datasource.microblog.paging.PostContextLoader
import dev.dimension.flare.data.datasource.microblog.paging.PostContextRemoteMediator
import dev.dimension.flare.data.datasource.microblog.paging.RemoteLoader
import dev.dimension.flare.data.datasource.microblog.paging.SharedHomeCacheResolver
import dev.dimension.flare.data.datasource.microblog.paging.TimelineDbPageCache
import dev.dimension.flare.data.datasource.microblog.paging.TimelineDbPageLoader
import dev.dimension.flare.data.datasource.microblog.paging.TimelineIngestPipeline
import dev.dimension.flare.data.datasource.microblog.paging.TimelinePageItem
import dev.dimension.flare.data.datasource.microblog.paging.TimelineRemoteMediator
import dev.dimension.flare.data.datasource.microblog.paging.toTimelinePagingSource
import dev.dimension.flare.data.datasource.microblog.pagingConfig
import dev.dimension.flare.data.datastore.AppDataStore
import dev.dimension.flare.data.repository.LoginExpiredException
import dev.dimension.flare.data.repository.SettingsRepository
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.ui.model.TimelineReadingPosition
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.presenter.home.TimelineViewport
import dev.dimension.flare.ui.presenter.home.shouldRefreshTimelineOnInitialize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import androidx.paging.PagingState as AndroidPagingState

@OptIn(ExperimentalPagingApi::class)
internal class ViewportRestoringRemoteMediator(
    private val delegate: RemoteMediator<OffsetFromStartPagingKey, TimelinePageItem>,
    private val viewport: TimelineViewport,
    private val pageCache: TimelineDbPageCache,
    private val database: CacheDatabase,
    private val pagingKey: String,
    private val activeSource: () -> PagingSource<*, *>?,
    private val onInitialRefreshLaunched: () -> Unit = {},
) : RemoteMediator<OffsetFromStartPagingKey, TimelinePageItem>() {
    override suspend fun initialize(): InitializeAction =
        delegate.initialize().also {
            if (it == InitializeAction.LAUNCH_INITIAL_REFRESH) {
                onInitialRefreshLaunched()
            }
        }

    override suspend fun load(
        loadType: LoadType,
        state: AndroidPagingState<OffsetFromStartPagingKey, TimelinePageItem>,
    ): MediatorResult {
        viewport.awaitRestoration()
        val source = activeSource()
        val result = delegate.load(loadType, state)
        if (loadType == LoadType.REFRESH &&
            result is MediatorResult.Success &&
            source != null &&
            !source.invalid &&
            pageCache.hasCurrentWindowChanged(database.pagingTimelineDao(), pagingKey)
        ) {
            source.invalidate()
        }
        return result
    }
}

internal class GapController(
    private val scope: CoroutineScope,
    private val activeMediator: () -> GapLoader?,
    private val cancelRestoration: () -> Unit,
) {
    private val mutableActivity = MutableStateFlow<Map<String, LoadState>>(emptyMap())
    val activity: StateFlow<Map<String, LoadState>> = mutableActivity.asStateFlow()

    fun reset() {
        mutableActivity.value = emptyMap()
    }

    fun activate(
        gap: UiTimelineV2.Gap,
        mediator: GapLoader?,
        onInserted: (List<String>) -> Unit,
    ) {
        scope.launch(Dispatchers.Main.immediate) {
            if (mutableActivity.value[gap.stableItemKey] is LoadState.Loading) return@launch
            if (mediator == null || mediator !== activeMediator()) {
                onInserted(emptyList())
                return@launch
            }
            cancelRestoration()
            mutableActivity.update { it + (gap.stableItemKey to LoadState.Loading) }
            try {
                val result = withContext(PlatformDispatchers.IO) { mediator.loadGap(gap) }
                onInserted(result.insertedKeys)
                if (mediator === activeMediator()) {
                    mutableActivity.update {
                        if (result.failure != null) {
                            it + (gap.stableItemKey to LoadState.Error(result.failure))
                        } else {
                            it - gap.stableItemKey
                        }
                    }
                }
            } catch (error: CancellationException) {
                onInserted(emptyList())
                if (mediator === activeMediator()) {
                    mutableActivity.update { it - gap.stableItemKey }
                }
                throw error
            } catch (error: Exception) {
                onInserted(emptyList())
                if (mediator === activeMediator()) {
                    mutableActivity.update { it + (gap.stableItemKey to LoadState.Error(error)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalPagingApi::class)
internal class TimelineRawSource(
    private val database: CacheDatabase? = null,
    private val appDataStore: AppDataStore? = null,
    private val settingsRepository: SettingsRepository? = null,
    private val refreshSessions: HomeTimelineRefreshSessions? = null,
    private val sharedHomeCacheResolverProvider: () -> SharedHomeCacheResolver? = { null },
    private val inAppNotification: InAppNotification? = null,
    private val appScope: CoroutineScope? = null,
    private val isHomeTimeline: Boolean = false,
    private val timelineTabItemId: String? = null,
    private val sourceActive: Flow<Boolean> = flowOf(true),
    private val sourceAccounts: Set<MicroBlogKey> = emptySet(),
    private val ingestPipeline: TimelineIngestPipeline = TimelineIngestPipeline.Default,
    private val allowLongTextTranslationDisplay: (RemoteLoader<UiTimelineV2>) -> Boolean = { false },
    private val isDetailList: Boolean = false,
    private val onViewportChanged: (TimelineViewport?) -> Unit = {},
    private val onContextMediatorChanged: (PostContextRemoteMediator?) -> Unit = {},
    private val onGapLoaderChanged: (GapLoader?) -> Unit = {},
    private val onStartupRefreshChanged: (Boolean) -> Unit = {},
) {
    fun createRawPager(
        remoteLoader: RemoteLoader<UiTimelineV2>,
        rememberPosition: Boolean,
        scope: CoroutineScope,
        enricherHub: TimelineEnricherHub,
        remoteLoaderFactory: (() -> RemoteLoader<UiTimelineV2>)? = null,
    ): Flow<PagingData<TimelineRecord>> =
        when (remoteLoader) {
            is NotSupportRemoteLoader<UiTimelineV2> -> {
                PagingData.emptyFlow(isError = false)
            }

            is CacheableRemoteLoader<UiTimelineV2> -> {
                cachePager(
                    loader = remoteLoader,
                    scope = scope,
                    rememberPosition = isHomeTimeline && timelineTabItemId != null && rememberPosition,
                    enricherHub = enricherHub,
                ).cachedIn(scope)
            }

            else -> {
                networkPager(remoteLoader, remoteLoaderFactory).cachedIn(scope)
            }
        }

    private fun cachePager(
        loader: CacheableRemoteLoader<UiTimelineV2>,
        scope: CoroutineScope,
        rememberPosition: Boolean,
        enricherHub: TimelineEnricherHub,
    ): Flow<PagingData<TimelineRecord>> =
        flow {
            val cacheDatabase = checkNotNull(database) { "CacheDatabase is required for cacheable timeline loaders" }
            val allowLongText = allowLongTextTranslationDisplay(loader)
            val pageCache = TimelineDbPageCache()
            val notifyError: (Throwable) -> Unit = { error ->
                if (error is LoginExpiredException) {
                    inAppNotification?.let { notification ->
                        scope.launch(Dispatchers.Main.immediate) {
                            notification.onError(Message.LoginExpired, error)
                        }
                    }
                }
            }
            val mediator =
                if (loader is PostContextLoader) {
                    PostContextRemoteMediator(
                        loader = loader,
                        database = cacheDatabase,
                        notifyError = notifyError,
                        ingestPipeline = ingestPipeline,
                        onBatchPersisted = { rows ->
                            enricherHub.onBatchPersisted(rows, allowLongText = true)
                        },
                    ).also(onContextMediatorChanged)
                } else {
                    TimelineRemoteMediator(
                        loader = loader,
                        database = cacheDatabase,
                        allowLongText = allowLongText,
                        notifyError = notifyError,
                        retainHistory = if (isHomeTimeline) rememberPosition else null,
                        sharedHomeResolverProvider = if (isDetailList || isHomeTimeline) null else sharedHomeCacheResolverProvider,
                        forceInitialRefresh = isDetailList,
                        accountKeys = sourceAccounts,
                        refreshSession =
                            if (isHomeTimeline && timelineTabItemId != null) {
                                checkNotNull(refreshSessions).forTimeline(timelineTabItemId, loader.pagingKey)
                            } else {
                                null
                            },
                        refreshOnInitialize = {
                            !rememberPosition &&
                                shouldRefreshTimelineOnInitialize(isHomeTimeline) {
                                    checkNotNull(settingsRepository).appSettings.first().refreshHomeTimelineOnLaunch
                                }
                        },
                        ingestPipeline = ingestPipeline,
                        onBatchPersisted = { rows ->
                            enricherHub.onBatchPersisted(rows, allowLongText)
                        },
                    )
                }
            onGapLoaderChanged(mediator as? GapLoader)
            val reading =
                if (rememberPosition) {
                    val dataStore = checkNotNull(appDataStore)
                    val settings = checkNotNull(settingsRepository)
                    val scopeForPrefs = checkNotNull(appScope)
                    TimelineViewport(
                        dataStore.homeTimelinePreferences,
                        loader.pagingKey,
                        checkNotNull(timelineTabItemId),
                        scopeForPrefs,
                        canSave = { sourceActive.first() && settings.appSettings.first().rememberHomeTimelinePosition },
                    )
                } else {
                    null
                }
            onViewportChanged(reading)
            onStartupRefreshChanged(
                reading != null && checkNotNull(settingsRepository).appSettings.first().refreshHomeTimelineOnLaunch,
            )
            val source = AtomicReference<OffsetFromStartPagingSource<TimelineRecord>?>(null)
            val remoteMediator =
                if (reading == null) {
                    mediator
                } else {
                    ViewportRestoringRemoteMediator(
                        delegate = mediator,
                        viewport = reading,
                        pageCache = pageCache,
                        database = cacheDatabase,
                        pagingKey = loader.pagingKey,
                        activeSource = source::load,
                        onInitialRefreshLaunched = { onStartupRefreshChanged(false) },
                    )
                }
            try {
                emitAll(
                    Pager(
                        config = offsetPagingConfig,
                        remoteMediator = TimelineRecordRemoteMediatorAdapter(remoteMediator),
                        pagingSourceFactory = {
                            val initialRestoreTarget: (suspend () -> TimelineReadingPosition?)? =
                                reading?.let { viewport ->
                                    {
                                        if (viewport.isRestorationPending) {
                                            viewport.peekSavedPosition()
                                        } else {
                                            null
                                        }
                                    }
                                }
                            val dbPageLoader = TimelineDbPageLoader(cacheDatabase, loader.pagingKey, pageCache, initialRestoreTarget)
                            OffsetFromStartPagingSource(TimelineRecordPageLoader(dbPageLoader)).also(source::store)
                        },
                    ).flow,
                )
            } finally {
                source.load()?.invalidate()
            }
        }

    private fun networkPager(
        loader: RemoteLoader<UiTimelineV2>,
        loaderFactory: (() -> RemoteLoader<UiTimelineV2>)? = null,
    ): Flow<PagingData<TimelineRecord>> {
        var firstLoader: RemoteLoader<UiTimelineV2>? = loader
        return Pager(
            config = pagingConfig,
            pagingSourceFactory = {
                val currentLoader = firstLoader ?: loaderFactory?.invoke() ?: loader
                firstLoader = null
                TimelineRecordPagingSourceAdapter(
                    currentLoader.toTimelinePagingSource(ingestPipeline = ingestPipeline),
                )
            },
        ).flow
    }
}

private class TimelineRecordPageLoader(
    private val delegate: TimelineDbPageLoader,
) : OffsetFromStartPageLoader<TimelineRecord> {
    override suspend fun load(
        offset: Int,
        limit: Int,
    ): List<TimelineRecord> = delegate.load(offset, limit).map(TimelineRecord::Cached)

    override suspend fun loadInitial(limit: Int): InitialPageLoad<TimelineRecord> =
        delegate.loadInitial(limit).let { initial ->
            InitialPageLoad(
                items = initial.items.map(TimelineRecord::Cached),
                hasMore = initial.hasMore,
            )
        }

    override fun refreshAnchorId(item: TimelineRecord): String? = (item as? TimelineRecord.Cached)?.pageItem?.identity?.timelineId

    override suspend fun loadRefresh(key: OffsetFromStartPagingKey.Refresh): List<TimelineRecord> =
        delegate.loadRefresh(key).map(TimelineRecord::Cached)

    override fun observeInvalidations(invalidate: () -> Unit): PageInvalidationSubscription = delegate.observeInvalidations(invalidate)
}

@OptIn(ExperimentalPagingApi::class)
private class TimelineRecordRemoteMediatorAdapter(
    private val delegate: RemoteMediator<OffsetFromStartPagingKey, TimelinePageItem>,
) : RemoteMediator<OffsetFromStartPagingKey, TimelineRecord>() {
    override suspend fun initialize(): InitializeAction = delegate.initialize()

    override suspend fun load(
        loadType: LoadType,
        state: AndroidPagingState<OffsetFromStartPagingKey, TimelineRecord>,
    ): MediatorResult =
        delegate.load(
            loadType = loadType,
            state =
                AndroidPagingState(
                    pages = emptyList(),
                    anchorPosition = state.anchorPosition,
                    config = state.config,
                    leadingPlaceholderCount = 0,
                ),
        )
}

private class TimelineRecordPagingSourceAdapter(
    private val delegate: PagingSource<String, UiTimelineV2>,
) : PagingSource<String, TimelineRecord>() {
    init {
        delegate.registerInvalidatedCallback {
            if (!invalid) invalidate()
        }
        registerInvalidatedCallback {
            if (!delegate.invalid) delegate.invalidate()
        }
    }

    override val jumpingSupported: Boolean
        get() = delegate.jumpingSupported

    override val keyReuseSupported: Boolean
        get() = delegate.keyReuseSupported

    override suspend fun load(params: LoadParams<String>): LoadResult<String, TimelineRecord> =
        when (val result = delegate.load(params)) {
            is LoadResult.Page -> {
                LoadResult.Page(
                    data = result.data.map(TimelineRecord::Raw),
                    prevKey = result.prevKey,
                    nextKey = result.nextKey,
                    itemsBefore = result.itemsBefore,
                    itemsAfter = result.itemsAfter,
                )
            }

            is LoadResult.Error -> {
                LoadResult.Error(result.throwable)
            }

            is LoadResult.Invalid -> {
                LoadResult.Invalid()
            }
        }

    override fun getRefreshKey(state: AndroidPagingState<String, TimelineRecord>): String? = null
}
