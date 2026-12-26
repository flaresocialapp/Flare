@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.dimension.flare.ui.presenter.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.paging.ItemSnapshotList
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.map
import dev.dimension.flare.common.InAppNotification
import dev.dimension.flare.common.PagingItems
import dev.dimension.flare.common.PagingState
import dev.dimension.flare.common.PlatformDispatchers
import dev.dimension.flare.common.collectAsPagingItems
import dev.dimension.flare.common.emptyFlow
import dev.dimension.flare.common.isEndOfList
import dev.dimension.flare.common.onEmpty
import dev.dimension.flare.common.onError
import dev.dimension.flare.common.onSuccess
import dev.dimension.flare.data.database.app.AppDatabase
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.datasource.microblog.paging.CacheableRemoteLoader
import dev.dimension.flare.data.datasource.microblog.paging.GapLoader
import dev.dimension.flare.data.datasource.microblog.paging.HomeTimelineRefreshSessions
import dev.dimension.flare.data.datasource.microblog.paging.ItemAccessObserver
import dev.dimension.flare.data.datasource.microblog.paging.PostContextRemoteMediator
import dev.dimension.flare.data.datasource.microblog.paging.RemoteLoader
import dev.dimension.flare.data.datasource.microblog.paging.SharedHomeCacheResolver
import dev.dimension.flare.data.datasource.microblog.paging.notSupported
import dev.dimension.flare.data.datasource.microblog.paging.toTimelinePagingSource
import dev.dimension.flare.data.datasource.microblog.pagingConfig
import dev.dimension.flare.data.datastore.AppDataStore
import dev.dimension.flare.data.model.tab.TimelineFilterConfig
import dev.dimension.flare.data.model.tab.TimelinePostContent
import dev.dimension.flare.data.model.tab.TimelinePostKind
import dev.dimension.flare.data.plugin.TimelineProcessorService
import dev.dimension.flare.data.plugin.timelineProcessorServiceOrNull
import dev.dimension.flare.data.repository.KeywordFilterPattern
import dev.dimension.flare.data.repository.LocalFilterRepository
import dev.dimension.flare.data.repository.MxgaRepository
import dev.dimension.flare.data.repository.SettingsRepository
import dev.dimension.flare.data.translation.PreTranslationService
import dev.dimension.flare.data.translation.TranslationSettingsSupport
import dev.dimension.flare.di.koinGet
import dev.dimension.flare.di.koinInject
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.model.PlatformRegistry
import dev.dimension.flare.model.ReferenceType
import dev.dimension.flare.ui.model.UiMedia
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.asTimelinePostItem
import dev.dimension.flare.ui.presenter.PresenterBase
import dev.dimension.flare.ui.presenter.TimelineReadingState
import dev.dimension.flare.ui.presenter.pipeline.AnchorGuard
import dev.dimension.flare.ui.presenter.pipeline.AutoAdvanceTracker
import dev.dimension.flare.ui.presenter.pipeline.GapController
import dev.dimension.flare.ui.presenter.pipeline.ItemAccessObserverEnricher
import dev.dimension.flare.ui.presenter.pipeline.ProcessedTimelineSnapshot
import dev.dimension.flare.ui.presenter.pipeline.RawPagingSnapshot
import dev.dimension.flare.ui.presenter.pipeline.TimelineContentPipeline
import dev.dimension.flare.ui.presenter.pipeline.TimelineEnricherHub
import dev.dimension.flare.ui.presenter.pipeline.TimelinePagingController
import dev.dimension.flare.ui.presenter.pipeline.TimelinePipelineFactory
import dev.dimension.flare.ui.presenter.pipeline.TimelinePipelineProfile
import dev.dimension.flare.ui.presenter.pipeline.TimelineRawSource
import dev.dimension.flare.ui.presenter.pipeline.TimelineRecord
import dev.dimension.flare.ui.presenter.pipeline.TranslationMaterializeStage
import dev.dimension.flare.ui.presenter.pipeline.awaitProcessedRefresh
import dev.dimension.flare.ui.presenter.pipeline.resolveRawAnchorIndex
import dev.dimension.flare.ui.presenter.pipeline.toPagingState
import dev.dimension.flare.web.shared.WebPresenter
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.error.InstanceCreationException
import org.koin.core.error.NoDefinitionFoundException
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.incrementAndFetch

public class TimelinePresenterOptions(
    public val allowLongTextTranslationDisplay: (RemoteLoader<UiTimelineV2>) -> Boolean = { false },
    public val transform: suspend (UiTimelineV2) -> UiTimelineV2 = { it },
)

@WebPresenter(name = "timeline", creatable = false)
public open class TimelinePresenter : PresenterBase<TimelineState> {
    private val baseLoader: Flow<RemoteLoader<UiTimelineV2>>
    public open val loader: Flow<RemoteLoader<UiTimelineV2>>
        get() = baseLoader
    private val options: TimelinePresenterOptions

    private val database: CacheDatabase by koinInject()
    private val appDataStore: AppDataStore by koinInject()
    private val preTranslationService: PreTranslationService by koinInject()
    private val settingsRepository: SettingsRepository by koinInject()
    private val appDatabase: AppDatabase by koinInject()
    private val refreshSessions: HomeTimelineRefreshSessions by koinInject()
    private val sharedHomeCacheResolver: SharedHomeCacheResolver by lazy {
        resolveOrFallback {
            SharedHomeCacheResolver(
                settingsRepository = settingsRepository,
                appDatabase = appDatabase,
                platformRegistry = platformRegistry,
                timelineResolver = settingsRepository.timelineResolver,
                refreshSessions = refreshSessions,
            )
        }
    }
    private val pipelineFactory: TimelinePipelineFactory by lazy {
        resolveOrFallback {
            TimelinePipelineFactory(
                appDataStore = appDataStore,
                settingsRepository = settingsRepository,
                localFilterRepository = localFilterRepository,
                mxgaRepository = mxgaRepository,
                platformRegistry = platformRegistry,
                preTranslationService = preTranslationService,
            )
        }
    }
    private val mxgaRepository: MxgaRepository by koinInject()
    private val platformRegistry: PlatformRegistry by koinInject()
    private val localFilterRepository: LocalFilterRepository by koinInject()
    private val inAppNotification: InAppNotification by koinInject()
    private val timelineProcessorService: TimelineProcessorService? by lazy {
        timelineProcessorServiceOrNull()
    }
    private val appScope: CoroutineScope by koinInject()

    private val timelineTabItemId: String?
    private val isHomeTimeline: Boolean
    private val contextMediator = MutableStateFlow<PostContextRemoteMediator?>(null)
    private val viewport = MutableStateFlow<TimelineViewport?>(null)
    private val homeMediator = MutableStateFlow<GapLoader?>(null)
    private val startupRefresh = MutableStateFlow(false)
    private val itemAccessEnricher = ItemAccessObserverEnricher()
    private val generationCounter = AtomicLong(0L)
    internal var sourceActive: Flow<Boolean> = flowOf(true)
    internal var sourceAccounts: Set<MicroBlogKey> = emptySet()

    public constructor(
        tabId: String? = null,
        loader: Flow<RemoteLoader<UiTimelineV2>> = flowOf(notSupported()),
        options: TimelinePresenterOptions = TimelinePresenterOptions(),
        isHomeTimeline: Boolean = false,
    ) : super() {
        this.baseLoader = loader
        this.options = options
        this.timelineTabItemId = tabId
        this.isHomeTimeline = isHomeTimeline
    }

    internal open fun allowLongTextTranslationDisplay(loader: RemoteLoader<UiTimelineV2>): Boolean =
        options.allowLongTextTranslationDisplay(loader)

    internal open fun keepContextAnchor(item: UiTimelineV2): Boolean = false

    protected open suspend fun transform(data: UiTimelineV2): UiTimelineV2 = options.transform(data)

    private fun rememberPositionFlow(): Flow<Boolean> =
        if (isHomeTimeline) {
            settingsRepository.appSettings
                .map { it.rememberHomeTimelinePosition }
                .distinctUntilChanged()
        } else {
            flowOf(false)
        }

    private fun createRawSource(
        isDetailList: Boolean = false,
        wireState: Boolean = !isDetailList,
    ): TimelineRawSource =
        TimelineRawSource(
            database = database,
            appDataStore = appDataStore,
            settingsRepository = settingsRepository,
            refreshSessions = refreshSessions,
            sharedHomeCacheResolverProvider = { sharedHomeCacheResolver },
            inAppNotification = inAppNotification,
            appScope = appScope,
            isHomeTimeline = isHomeTimeline,
            timelineTabItemId = timelineTabItemId,
            sourceActive = sourceActive,
            sourceAccounts = sourceAccounts,
            allowLongTextTranslationDisplay = ::allowLongTextTranslationDisplay,
            isDetailList = isDetailList,
            onViewportChanged = { if (wireState) viewport.value = it },
            onContextMediatorChanged = { if (wireState) contextMediator.value = it },
            onGapLoaderChanged = { if (wireState) homeMediator.value = it },
            onStartupRefreshChanged = { if (wireState) startupRefresh.value = it },
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun createRawFlow(
        rememberPositionFlow: Flow<Boolean>,
        pipeline: TimelineContentPipeline,
        gapController: GapController,
        autoAdvanceTracker: AutoAdvanceTracker,
        rawGeneration: MutableStateFlow<Long>,
    ): Flow<PagingData<TimelineRecord>> =
        loader
            .combine(rememberPositionFlow) { source, enabled -> source to enabled }
            .combine(sourceActive) { (source, enabled), active ->
                (if (active) source else notSupported()) to enabled
            }.combine(database.timelineResets) { source, _ -> source }
            .flatMapLatest { (remoteLoader, enabled) ->
                flow {
                    coroutineScope {
                        val sourceScope = this
                        viewport.value?.deactivate()
                        viewport.value = null
                        gapController.reset()
                        autoAdvanceTracker.reset()
                        contextMediator.value = null
                        homeMediator.value = null
                        startupRefresh.value = false
                        pipeline.enricherHub.onSourceReset()
                        rawGeneration.value = generationCounter.incrementAndFetch()
                        val observer = remoteLoader as? ItemAccessObserver
                        try {
                            emitAll(
                                createRawSource()
                                    .createRawPager(
                                        remoteLoader = remoteLoader,
                                        rememberPosition = enabled,
                                        scope = sourceScope,
                                        enricherHub = pipeline.enricherHub,
                                    ).onEach {
                                        itemAccessEnricher.setPendingObserver(observer)
                                    },
                            )
                        } finally {
                            itemAccessEnricher.clearObserver(observer)
                        }
                    }
                }
            }.catch {
                emitAll(PagingData.emptyFlow(isError = true))
            }

    @Composable
    internal fun collectProcessedSnapshot(): Pair<ProcessedTimelineSnapshot, TimelinePagingController> {
        val session = collectSession()
        return session.snapshot to session.controller
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Composable
    private fun collectSession(): TimelineSession {
        val scope = rememberCoroutineScope()
        val gapController =
            remember(scope) {
                GapController(
                    scope = scope,
                    activeMediator = { homeMediator.value },
                    cancelRestoration = { viewport.value?.cancelRestoration() },
                )
            }
        val autoAdvanceTracker = remember(this) { AutoAdvanceTracker() }
        val positionEnabledFlow = remember(this) { rememberPositionFlow() }
        val pipeline =
            remember(this, gapController) {
                pipelineFactory.create(
                    profile = TimelinePipelineProfile.DefaultTimeline.copy(includeGapInteraction = true),
                    timelineTabItemId = timelineTabItemId,
                    anchorGuard = AnchorGuard(::keepContextAnchor),
                    gapActivity = gapController.activity,
                    gapEnabledFlow = positionEnabledFlow,
                    onActivateGap = { gap, onInserted -> gapController.activate(gap, homeMediator.value, onInserted) },
                    customItemTransform = ::transform,
                    timelineProcessorService = timelineProcessorService,
                    accessObserverEnricher = itemAccessEnricher,
                )
            }
        val rawGeneration = remember(this) { MutableStateFlow(0L) }
        val rawFlow =
            remember(this, pipeline, gapController, autoAdvanceTracker, rawGeneration) {
                createRawFlow(
                    rememberPositionFlow = positionEnabledFlow,
                    pipeline = pipeline,
                    gapController = gapController,
                    autoAdvanceTracker = autoAdvanceTracker,
                    rawGeneration = rawGeneration,
                )
            }
        val rawItems = rawFlow.collectAsPagingItems()
        remember(rawItems) {
            rawItems.onRefreshPresented = {
                itemAccessEnricher.onRefreshPresented()
            }
        }
        val contextLoadStatesState =
            remember(this) {
                contextMediator.flatMapLatest { it?.loadStates ?: flowOf(null) }
            }.collectAsState(null)
        val sourceGenerationState = rawGeneration.collectAsState()
        LaunchedEffect(rawItems) {
            contextMediator.collectLatest { mediator ->
                mediator?.retryWhenReady(snapshotFlow { rawItems.loadState.mediator }, rawItems::retry)
            }
        }
        val initialSnapshot =
            remember(rawItems) {
                ProcessedTimelineSnapshot(
                    sourceGeneration = rawGeneration.value,
                    entries = persistentListOf(),
                    rawSnapshotRef = rawItems.itemSnapshotList,
                    loadState = rawItems.loadState,
                    contextLoadStates = null,
                )
            }
        val processedSnapshots = remember(rawItems) { MutableStateFlow<ProcessedTimelineSnapshot?>(initialSnapshot) }
        LaunchedEffect(pipeline, rawItems) {
            pipeline
                .process(
                    rawSnapshots =
                        snapshotFlow {
                            RawPagingSnapshot(
                                sourceGeneration = sourceGenerationState.value,
                                items = rawItems.itemSnapshotList,
                                loadState = rawItems.loadState,
                                contextLoadStates = contextLoadStatesState.value,
                            )
                        },
                ).collect { processed ->
                    processedSnapshots.value = processed
                }
        }
        val processedSnapshot = processedSnapshots.collectAsState().value ?: initialSnapshot
        val reading by viewport.collectAsState()
        val target by remember(reading) { reading?.target ?: flowOf(null) }.collectAsState(null)
        LaunchedEffect(processedSnapshot, reading, target) {
            val restorationBlocking =
                reading?.isRestorationPending == true && processedSnapshot.loadState.source.append.isEndOfList
            autoAdvanceTracker.nextPrefetchIndex(processedSnapshot, restorationBlocking)?.let { prefetchIndex ->
                rawItems.prefetch(prefetchIndex)
            }
        }
        val controller =
            remember(rawItems, processedSnapshots, pipeline) {
                object : TimelinePagingController {
                    override val rawItems: PagingItems<TimelineRecord> = rawItems

                    override suspend fun refreshSuspend() {
                        awaitProcessedRefresh(rawItems, processedSnapshots)
                    }

                    override fun retry() {
                        val queued = contextMediator.value?.prepareRetry() == true
                        if (!queued || rawItems.loadState.source.hasError) {
                            rawItems.retry()
                        }
                    }

                    override fun onItemAccessed(item: UiTimelineV2) {
                        pipeline.enricherHub.onItemAccessed(item)
                    }
                }
            }
        return TimelineSession(
            scope = scope,
            pipeline = pipeline,
            autoAdvanceTracker = autoAdvanceTracker,
            processedSnapshots = processedSnapshots,
            snapshot = processedSnapshot,
            controller = controller,
        )
    }

    @Composable
    final override fun body(): TimelineState {
        val session = collectSession()
        val processedSnapshot = session.snapshot
        val rawItems = session.controller.rawItems
        val reading by viewport.collectAsState()
        val target by remember(reading) { reading?.target ?: flowOf(null) }.collectAsState(null)
        val newContent by remember(reading) { reading?.hasNewContent ?: flowOf(false) }.collectAsState(false)
        val atLatest by remember(reading) { reading?.isAtLatest ?: flowOf(true) }.collectAsState(true)
        val refreshOnLaunch by startupRefresh.collectAsState()
        LaunchedEffect(reading) { reading?.restore() }
        LaunchedEffect(reading, target, processedSnapshot) {
            val source = processedSnapshot.loadState.source
            if (source.refresh is LoadState.NotLoading) {
                reading
                    ?.cacheChanged(
                        keys = processedSnapshot.entries.map { it.item.stableItemKey },
                        endOfCache = source.append.isEndOfList,
                        firstPostKey =
                            processedSnapshot.entries
                                .firstOrNull { !it.item.isPaginationGap }
                                ?.item
                                ?.stableItemKey,
                    )?.let {
                        processedSnapshot.rawSnapshotRef.lastIndex
                            .takeIf { index -> index >= 0 }
                            ?.let(rawItems::prefetch)
                    }
            }
        }
        LaunchedEffect(reading, target, refreshOnLaunch) {
            val activeReading = reading
            if (activeReading != null && refreshOnLaunch) {
                activeReading.awaitRestoration()
                if (startupRefresh.compareAndSet(expect = true, update = false)) {
                    session.scope.launch(Dispatchers.Main) {
                        val current = session.processedSnapshots.value ?: processedSnapshot
                        rawItems.ensureRefreshAnchor(preferAnchor = true) { rawSnapshot ->
                            resolveRawAnchorIndex(current, rawSnapshot, activeReading)
                        }
                        rawItems.refresh()
                    }
                }
            }
        }
        DisposableEffect(reading) {
            onDispose { reading?.savePosition() }
        }
        val autoAdvanceStopped =
            remember(processedSnapshot, session.autoAdvanceTracker) {
                session.autoAdvanceTracker.isNoGrowthStopped(processedSnapshot)
            }
        val listState =
            processedSnapshot.toPagingState(
                rawItems = rawItems,
                prefetchDistance = pagingConfig.prefetchDistance,
                autoAdvanceStopped = autoAdvanceStopped,
                onRefreshSuspend = session.controller::refreshSuspend,
                onRetry = session.controller::retry,
                onItemAccessed = session.controller::onItemAccessed,
            )
        val publishedTarget = target
        return object : TimelineState {
            override val listState = listState
            override val reading =
                reading?.let { value ->
                    object : TimelineReadingState {
                        // UIKit and Compose can still hold this model after a gap tap cancels its bookmark.
                        override val restorePosition
                            get() = publishedTarget?.takeIf { it === value.target.value }
                        override val hasNewContent = newContent
                        override val isAtLatest = atLatest

                        override fun viewportChanged(
                            index: Int,
                            offset: Double,
                            itemKey: String?,
                        ) = value.viewportChanged(index, offset, itemKey)

                        override fun positionChanged(
                            index: Int,
                            offset: Double,
                            itemKey: String?,
                        ) = value.positionChanged(index, offset, itemKey)

                        override fun savePosition() = value.savePosition()

                        override fun restorationFinished() = value.restorationFinished(publishedTarget)

                        override fun restoreCurrentPosition() = value.restoreCurrentPosition()

                        override fun showLatest() = value.showLatest()
                    }
                }

            override fun refreshAsync() {
                session.scope.launch {
                    refresh()
                }
            }

            override suspend fun refresh() {
                session.pipeline.enricherHub.onRefreshRequested()
                session.autoAdvanceTracker.reset()
                listState
                    .onSuccess {
                        reading?.let { activeReading ->
                            val current = session.processedSnapshots.value ?: processedSnapshot
                            rawItems.ensureRefreshAnchor { rawSnapshot ->
                                resolveRawAnchorIndex(current, rawSnapshot, activeReading)
                            }
                        }
                        refreshSuspend()
                    }.onEmpty {
                        refresh()
                    }.onError {
                        onRetry()
                    }
            }
        }
    }

    // Temporary compatibility bridge for ProfileMediaPresenter until Task 8 migrates it to collectProcessedSnapshot().
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun createPager(scope: CoroutineScope): Flow<PagingData<UiTimelineV2>> =
        loader
            .combine(rememberPositionFlow()) { source, enabled -> source to enabled }
            .combine(sourceActive) { (source, enabled), active ->
                (if (active) source else notSupported()) to enabled
            }.combine(database.timelineResets) { source, _ -> source }
            .flatMapLatest { (remoteLoader, enabled) ->
                flow {
                    coroutineScope {
                        val sourceScope = this
                        val translationOptions = TranslationSettingsSupport.displayOptionsFlow(appDataStore)
                        val translationStage = TranslationMaterializeStage(translationOptions)
                        val visibility =
                            combine(
                                localFilterRepository.getFlow(forTimeline = true),
                                observeTimelineFilterConfig(settingsRepository, timelineTabItemId),
                                settingsRepository.appSettings.map { it.mxgaEnabled }.distinctUntilChanged(),
                                mxgaRepository.snapshot,
                            ) { filters, config, mxgaEnabled, snapshot ->
                                TimelineVisibility(filters, config, mxgaEnabled, snapshot, platformRegistry)
                            }.shareIn(sourceScope, SharingStarted.Lazily, replay = 1)
                        emitAll(
                            createRawSource(wireState = false)
                                .createRawPager(
                                    remoteLoader = remoteLoader,
                                    rememberPosition = enabled,
                                    scope = sourceScope,
                                    enricherHub = TimelineEnricherHub(emptyList()),
                                ).flatMapLatest { pagingData ->
                                    translationOptions.combine(visibility) { options, visible ->
                                        withContext(PlatformDispatchers.IO) {
                                            pagingData
                                                .map { record -> translationStage.materialize(record, options) }
                                                .filter {
                                                    (keepContextAnchor(it) || visible.isVisible(it)) &&
                                                        (enabled || it !is UiTimelineV2.Gap)
                                                }.map { item ->
                                                    if (item is UiTimelineV2.Gap) item else transform(item)
                                                }
                                        }
                                    }
                                },
                        )
                    }
                }
            }.catch {
                emitAll(PagingData.emptyFlow(isError = true))
            }.cachedIn(scope)

    // Temporary compatibility bridge for detailPagingFlow until Task 8 moves it to TimelineDetailPaging.kt.
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun createDetailPager(loader: CacheableRemoteLoader<UiTimelineV2>): Flow<PagingData<UiTimelineV2>> =
        database.timelineResets.flatMapLatest {
            flow {
                coroutineScope {
                    val translationStage = TranslationMaterializeStage(TranslationSettingsSupport.displayOptionsFlow(appDataStore))
                    emitAll(
                        createRawSource(isDetailList = true, wireState = false)
                            .createRawPager(
                                remoteLoader = loader,
                                rememberPosition = false,
                                scope = this,
                                enricherHub = TimelineEnricherHub(emptyList()),
                            ).flatMapLatest { pagingData ->
                                translationStage.inputFlow.map { options ->
                                    withContext(PlatformDispatchers.IO) {
                                        pagingData.map { record ->
                                            translationStage.materialize(record, options)
                                        }
                                    }
                                }
                            },
                    )
                }
            }
        }

    private class TimelineSession(
        val scope: CoroutineScope,
        val pipeline: TimelineContentPipeline,
        val autoAdvanceTracker: AutoAdvanceTracker,
        val processedSnapshots: MutableStateFlow<ProcessedTimelineSnapshot?>,
        val snapshot: ProcessedTimelineSnapshot,
        val controller: TimelinePagingController,
    )
}

private inline fun <reified T : Any> resolveOrFallback(fallback: () -> T): T =
    try {
        koinGet<T>()
    } catch (_: NoDefinitionFoundException) {
        fallback()
    } catch (error: InstanceCreationException) {
        if (generateSequence(error.cause) { it.cause }.any { it is NoDefinitionFoundException }) {
            fallback()
        } else {
            throw error
        }
    }

private fun resolveRawAnchorIndex(
    processed: ProcessedTimelineSnapshot,
    rawSnapshot: ItemSnapshotList<TimelineRecord>,
    viewport: TimelineViewport,
): Int? {
    val presentedIndex = viewport.positionIndex(processed.entries.map { it.item.stableItemKey }) ?: return null
    if (processed.rawSnapshotRef === rawSnapshot) {
        return processed.resolveRawAnchorIndex(presentedIndex)
    }
    val key =
        processed.entries
            .getOrNull(presentedIndex)
            ?.item
            ?.stableItemKey ?: return null
    return rawSnapshot.indexOfFirst { it?.stableKey == key }.takeIf { it >= 0 }
}

internal fun detailPagingFlow(loaderFactory: () -> RemoteLoader<UiTimelineV2>): Flow<PagingData<UiTimelineV2>> =
    flow {
        val initialLoader = loaderFactory()
        if (initialLoader is CacheableRemoteLoader<UiTimelineV2>) {
            val presenter = TimelinePresenter(options = TimelinePresenterOptions(allowLongTextTranslationDisplay = { true }))
            emitAll(presenter.createDetailPager(initialLoader))
        } else {
            var firstLoader: RemoteLoader<UiTimelineV2>? = initialLoader
            emitAll(
                Pager(config = pagingConfig) {
                    val loader = firstLoader ?: loaderFactory()
                    firstLoader = null
                    loader.toTimelinePagingSource()
                }.flow,
            )
        }
    }.catch {
        emitAll(PagingData.emptyFlow(isError = true))
    }

internal suspend fun shouldRefreshTimelineOnInitialize(
    isHomeTimeline: Boolean,
    refreshHomeTimelineOnLaunch: suspend () -> Boolean,
): Boolean = !isHomeTimeline || refreshHomeTimelineOnLaunch()

@Immutable
public interface TimelineState {
    public val reading: TimelineReadingState? get() = null
    public val listState: PagingState<UiTimelineV2>

    public fun refreshAsync()

    public suspend fun refresh()
}

internal fun UiTimelineV2.matchesKeywordFilters(filters: List<KeywordFilterPattern>): Boolean =
    if (this is UiTimelineV2.Gap || filters.isEmpty()) {
        true
    } else {
        !filters.any { filter ->
            searchText.orEmpty().matches(filter)
        }
    }

private fun String.matches(filter: KeywordFilterPattern): Boolean =
    if (filter.isRegex) {
        filter.regex?.containsMatchIn(this) == true
    } else {
        contains(filter.keyword, ignoreCase = true)
    }

internal fun UiTimelineV2.matchesTimelineFilter(filterConfig: TimelineFilterConfig): Boolean {
    if (filterConfig.excludedKinds.isEmpty() && filterConfig.excludedContents.isEmpty()) {
        return true
    }
    val post = asTimelinePostItem() ?: return true
    val traits = post.traits()
    return filterConfig.excludedKinds.none(traits.kinds::contains) &&
        filterConfig.excludedContents.none(traits.contents::contains)
}

internal data class TimelinePostTraits(
    val kinds: Set<TimelinePostKind>,
    val contents: Set<TimelinePostContent>,
)

internal fun UiTimelineV2.TimelinePostItem.traits(): TimelinePostTraits {
    val visiblePost = displayPost
    val kinds =
        buildSet {
            val currentUserKey = visiblePost.user?.key
            val hasParentFromOtherUser =
                currentUserKey != null &&
                    presentation.inlineParents.any { parent ->
                        parent.displayPost.user
                            ?.key
                            ?.let { it != currentUserKey } == true
                    }
            if (hasParentFromOtherUser) {
                add(TimelinePostKind.Reply)
            }
            if (presentation.repost != null) {
                add(TimelinePostKind.Repost)
            }
            if (presentation.quotes.isNotEmpty()) {
                add(TimelinePostKind.Quote)
            }
            if (
                visiblePost.references.none { it.type == ReferenceType.Reply } &&
                presentation.inlineParents.isEmpty() &&
                presentation.repost == null &&
                presentation.quotes.isEmpty()
            ) {
                add(TimelinePostKind.Original)
            }
        }
    val contents =
        buildSet {
            val hasVisualMedia =
                visiblePost.images.any {
                    it is UiMedia.Image || it is UiMedia.Gif || it is UiMedia.Ugoira ||
                        it is UiMedia.Video
                }
            if (visiblePost.content.original.raw
                    .isNotBlank() && !hasVisualMedia
            ) {
                add(TimelinePostContent.Text)
            }
            if (visiblePost.images.any { it is UiMedia.Image || it is UiMedia.Gif || it is UiMedia.Ugoira }) {
                add(TimelinePostContent.Image)
            }
            if (visiblePost.images.any { it is UiMedia.Video }) {
                add(TimelinePostContent.Video)
            }
            if (visiblePost.isTimelineFilterEmpty()) {
                add(TimelinePostContent.Other)
            }
        }
    return TimelinePostTraits(
        kinds = kinds,
        contents = contents,
    )
}

private fun UiTimelineV2.Post.isTimelineFilterEmpty(): Boolean =
    content.original.raw.isBlank() &&
        contentWarning?.original?.raw.isNullOrBlank() &&
        images.isEmpty() &&
        poll == null &&
        card == null

internal fun observeTimelineFilterConfig(
    settingsRepository: SettingsRepository,
    timelineTabItemId: String?,
): Flow<TimelineFilterConfig> =
    if (timelineTabItemId == null) {
        flowOf(TimelineFilterConfig())
    } else {
        settingsRepository
            .homeTimelineTab(timelineTabItemId)
            .map { it?.filterConfig ?: TimelineFilterConfig() }
            .distinctUntilChanged()
    }
