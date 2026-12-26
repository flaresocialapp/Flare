package dev.dimension.flare.ui.presenter.pipeline

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.paging.Pager
import androidx.paging.PagingData
import androidx.paging.map
import dev.dimension.flare.common.InAppNotification
import dev.dimension.flare.common.PagingState
import dev.dimension.flare.common.PlatformDispatchers
import dev.dimension.flare.common.collectAsPagingItems
import dev.dimension.flare.common.emptyFlow
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.datasource.microblog.paging.CacheableRemoteLoader
import dev.dimension.flare.data.datasource.microblog.paging.PagingRequest
import dev.dimension.flare.data.datasource.microblog.paging.PagingResult
import dev.dimension.flare.data.datasource.microblog.paging.RemoteLoader
import dev.dimension.flare.data.datasource.microblog.paging.toTimelinePagingSource
import dev.dimension.flare.data.datasource.microblog.pagingConfig
import dev.dimension.flare.data.datastore.AppDataStore
import dev.dimension.flare.data.plugin.timelineProcessorServiceOrNull
import dev.dimension.flare.data.translation.PreTranslationService
import dev.dimension.flare.data.translation.TranslationSettingsSupport
import dev.dimension.flare.di.koinGet
import dev.dimension.flare.ui.model.UiState
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.takeSuccess
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.koin.core.error.InstanceCreationException
import org.koin.core.error.NoDefinitionFoundException

@Composable
internal fun rememberDetailPagingState(
    loaderFlow: Flow<RemoteLoader<UiTimelineV2>>,
    profile: TimelinePipelineProfile = TimelinePipelineProfile.DetailList,
): PagingState<UiTimelineV2> =
    rememberDetailPagingStateFromFactories(
        loaderFactoryFlow = remember(loaderFlow) { loaderFlow.map { loader -> { loader } } },
        profile = profile,
    )

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
internal fun rememberDetailPagingStateFromFactories(
    loaderFactoryFlow: Flow<() -> RemoteLoader<UiTimelineV2>>,
    profile: TimelinePipelineProfile = TimelinePipelineProfile.DetailList,
): PagingState<UiTimelineV2> {
    val database = remember { resolveOptional<CacheDatabase>() }
    val appDataStore = remember { resolveOptional<AppDataStore>() }
    val preTranslationService = remember { resolveOptional<PreTranslationService>() }
    val inAppNotification = remember { resolveOptional<InAppNotification>() }
    val pipeline =
        remember(profile, appDataStore, preTranslationService) {
            createDetailPipeline(
                profile = profile,
                appDataStore = appDataStore,
                preTranslationService = preTranslationService,
            )
        }
    val autoAdvanceTracker = remember(loaderFactoryFlow, profile) { AutoAdvanceTracker() }
    val rawSource =
        remember(database, inAppNotification, profile) {
            TimelineRawSource(
                database = database,
                inAppNotification = inAppNotification,
                allowLongTextTranslationDisplay = { profile.allowLongTextTranslation },
                isDetailList = true,
            )
        }
    val rawFlow =
        remember(loaderFactoryFlow, database, rawSource, pipeline, autoAdvanceTracker) {
            val sourceFlow =
                if (database != null) {
                    loaderFactoryFlow.combine(database.timelineResets) { source, _ -> source }
                } else {
                    loaderFactoryFlow
                }
            sourceFlow
                .flatMapLatest { loaderFactory ->
                    flow {
                        coroutineScope {
                            autoAdvanceTracker.reset()
                            pipeline.enricherHub.onSourceReset()
                            val initialLoader = loaderFactory()
                            emitAll(
                                rawSource.createRawPager(
                                    remoteLoader = initialLoader,
                                    rememberPosition = false,
                                    scope = this,
                                    enricherHub = pipeline.enricherHub,
                                    remoteLoaderFactory = loaderFactory,
                                ),
                            )
                        }
                    }.catch { error ->
                        if (error is CancellationException) throw error
                        emitAll(PagingData.emptyFlow(isError = true))
                    }
                }
        }
    val rawItems = rawFlow.collectAsPagingItems()
    val initialSnapshot =
        remember(rawItems) {
            ProcessedTimelineSnapshot(
                sourceGeneration = rawItems.currentGeneration,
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
                            sourceGeneration = rawItems.currentGeneration,
                            items = rawItems.itemSnapshotList,
                            loadState = rawItems.loadState,
                            contextLoadStates = null,
                        )
                    },
            ).collect { processed ->
                processedSnapshots.value = processed
            }
    }
    val processedSnapshot = processedSnapshots.collectAsState().value ?: initialSnapshot
    LaunchedEffect(processedSnapshot) {
        autoAdvanceTracker.nextPrefetchIndex(processedSnapshot, restorationBlocking = false)?.let { prefetchIndex ->
            rawItems.prefetch(prefetchIndex)
        }
    }
    val onRefreshSuspend =
        remember(rawItems, processedSnapshots, pipeline, autoAdvanceTracker) {
            suspend {
                pipeline.enricherHub.onRefreshRequested()
                autoAdvanceTracker.reset()
                awaitProcessedRefresh(rawItems, processedSnapshots)
            }
        }
    return processedSnapshot.toPagingState(
        rawItems = rawItems,
        prefetchDistance = pagingConfig.prefetchDistance,
        autoAdvanceStopped = autoAdvanceTracker.isNoGrowthStopped(processedSnapshot),
        onRefreshSuspend = onRefreshSuspend,
        onRetry = rawItems::retry,
        onItemAccessed = pipeline.enricherHub::onItemAccessed,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun detailPagingFlow(loaderFactory: () -> RemoteLoader<UiTimelineV2>): Flow<PagingData<UiTimelineV2>> =
    flow {
        val initialLoader = loaderFactory()
        if (initialLoader is CacheableRemoteLoader<UiTimelineV2>) {
            val database = koinGet<CacheDatabase>()
            val appDataStore = koinGet<AppDataStore>()
            val preTranslationService = koinGet<PreTranslationService>()
            val rawSource =
                TimelineRawSource(
                    database = database,
                    inAppNotification = resolveOptional(),
                    allowLongTextTranslationDisplay = { true },
                    isDetailList = true,
                )
            val enricherHub = TimelineEnricherHub(listOf(PreTranslationEnricher(preTranslationService)))
            emitAll(
                database.timelineResets.flatMapLatest {
                    flow {
                        coroutineScope {
                            val translationStage =
                                TranslationMaterializeStage(TranslationSettingsSupport.displayOptionsFlow(appDataStore))
                            emitAll(
                                rawSource
                                    .createRawPager(
                                        remoteLoader = initialLoader,
                                        rememberPosition = false,
                                        scope = this,
                                        enricherHub = enricherHub,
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
                },
            )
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

@Composable
internal fun rememberBoundTimelineItems(
    current: UiState<UiTimelineV2>,
    header: ImmutableList<UiTimelineV2>,
    pipeline: TimelineContentPipeline?,
): Pair<UiState<UiTimelineV2>, ImmutableList<UiTimelineV2>> {
    if (pipeline == null) {
        return current to header
    }
    val currentData = current.takeSuccess()
    val combinedItems =
        remember(currentData, header) {
            buildList(capacity = (if (currentData != null) 1 else 0) + header.size) {
                if (currentData != null) add(currentData)
                addAll(header)
            }
        }
    val lastEmitted = remember(pipeline) { arrayOfNulls<List<UiTimelineV2>>(1) }
    val itemsFlow =
        remember(pipeline) {
            lastEmitted[0] = combinedItems
            MutableSharedFlow<List<UiTimelineV2>>(
                replay = 1,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            ).also { it.tryEmit(combinedItems) }
        }
    SideEffect {
        if (lastEmitted[0] !== combinedItems) {
            lastEmitted[0] = combinedItems
            itemsFlow.tryEmit(combinedItems)
        }
    }
    val observed by remember(pipeline) {
        pipeline.observeItemsWithSource(itemsFlow, dispatcher = Dispatchers.Main.immediate)
    }.collectAsState(initial = ObservedTimelineItems(source = combinedItems, items = combinedItems.toImmutableList()))
    if (observed.source !== combinedItems) {
        return current to header
    }
    val boundItems = observed.items
    return remember(current, header, boundItems) {
        val expectedSize = (if (currentData != null) 1 else 0) + header.size
        if (boundItems.size != expectedSize) {
            return@remember current to header
        }
        val nextCurrent =
            if (current is UiState.Success) {
                val updated = boundItems[0]
                if (updated === current.data) current else UiState.Success(updated)
            } else {
                current
            }
        val headerOffset = if (currentData != null) 1 else 0
        val nextHeader =
            if (header.isEmpty()) {
                header
            } else {
                var changed = false
                val mapped =
                    List(header.size) { index ->
                        val original = header[index]
                        val updated = boundItems[headerOffset + index]
                        if (updated !== original) {
                            changed = true
                        }
                        updated
                    }
                if (changed) mapped.toImmutableList() else header
            }
        nextCurrent to nextHeader
    }
}

internal fun failingRemoteLoader(error: Throwable): RemoteLoader<UiTimelineV2> =
    object : RemoteLoader<UiTimelineV2> {
        override suspend fun load(
            pageSize: Int,
            request: PagingRequest,
        ): PagingResult<UiTimelineV2> = throw error
    }

private fun createDetailPipeline(
    profile: TimelinePipelineProfile,
    appDataStore: AppDataStore?,
    preTranslationService: PreTranslationService?,
): TimelineContentPipeline {
    if (profile != TimelinePipelineProfile.DetailList) {
        val factory = resolveOptional<TimelinePipelineFactory>()
        if (factory != null) {
            return factory.create(profile = profile)
        }
    }
    val processorService = if (profile.includePluginWidgets) timelineProcessorServiceOrNull() else null
    val enrichers =
        buildList {
            if (profile.includeTranslationMaterialize && preTranslationService != null) {
                add(PreTranslationEnricher(preTranslationService))
            }
            if (profile.includePluginWidgets) {
                add(PluginWidgetEnricher(processorService))
            }
        }
    val translationStage =
        if (profile.includeTranslationMaterialize && appDataStore != null) {
            TranslationMaterializeStage(TranslationSettingsSupport.displayOptionsFlow(appDataStore))
        } else {
            null
        }
    val overlayStages =
        if (profile.includePluginWidgets) {
            listOf(PluginWidgetOverlayStage(processorService))
        } else {
            emptyList()
        }
    return TimelineContentPipeline(
        enricherHub = TimelineEnricherHub(enrichers),
        translationStage = translationStage,
        overlayStages = overlayStages,
    )
}

private inline fun <reified T : Any> resolveOptional(): T? =
    try {
        koinGet<T>()
    } catch (_: NoDefinitionFoundException) {
        null
    } catch (error: InstanceCreationException) {
        if (generateSequence(error.cause) { it.cause }.any { it is NoDefinitionFoundException }) {
            null
        } else {
            throw error
        }
    }
