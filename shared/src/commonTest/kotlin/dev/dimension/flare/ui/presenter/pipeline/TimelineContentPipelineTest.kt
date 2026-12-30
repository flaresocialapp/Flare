package dev.dimension.flare.ui.presenter.pipeline

import androidx.paging.CombinedLoadStates
import androidx.paging.ItemSnapshotList
import androidx.paging.LoadState
import androidx.paging.LoadStates
import dev.dimension.flare.common.TestFormatter
import dev.dimension.flare.data.database.cache.dao.DbTimelinePageIdentity
import dev.dimension.flare.data.database.cache.model.DbStatus
import dev.dimension.flare.data.database.cache.model.DbTranslation
import dev.dimension.flare.data.database.cache.model.TranslationDisplayOptions
import dev.dimension.flare.data.database.cache.model.TranslationEntityType
import dev.dimension.flare.data.database.cache.model.TranslationPayload
import dev.dimension.flare.data.database.cache.model.TranslationStatus
import dev.dimension.flare.data.database.cache.model.sourceHash
import dev.dimension.flare.data.database.cache.model.translationPayload
import dev.dimension.flare.data.datasource.microblog.paging.TimelinePageItem
import dev.dimension.flare.data.model.tab.TimelineFilterConfig
import dev.dimension.flare.data.plugin.TimelineProcessorService
import dev.dimension.flare.data.repository.KeywordFilterPattern
import dev.dimension.flare.data.repository.MxgaSnapshot
import dev.dimension.flare.di.startKoin
import dev.dimension.flare.di.testSingle
import dev.dimension.flare.model.AccountType
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.testPlatformRegistry
import dev.dimension.flare.ui.humanizer.PlatformFormatter
import dev.dimension.flare.ui.model.UiPluginWidgetCard
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.UiWidgetTone
import dev.dimension.flare.ui.model.createSamplePost
import dev.dimension.flare.ui.presenter.attachPluginWidgets
import dev.dimension.flare.ui.presenter.home.TimelineVisibility
import dev.dimension.flare.ui.render.toUi
import dev.dimension.flare.ui.render.toUiPlainText
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class TimelineContentPipelineTest {
    @BeforeTest
    fun setup() {
        startKoin {
            modules(
                module {
                    testSingle<PlatformFormatter> { TestFormatter() }
                },
            )
        }
    }

    @AfterTest
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun runsStagesInExactOrderAndNeverSubmitsFilteredOutPostsToEnricher() =
        runTest {
            val events = mutableListOf<String>()
            val service = RecordingTimelineProcessorService(onSubmit = { events.add("submit") })
            val pluginEnricher = PluginWidgetEnricher(service)
            val accountType = AccountType.Specific(MicroBlogKey("user", "sampleHost"))
            val normalPost = createSamplePost(id = "normal", text = "hello world").copy(accountType = accountType)
            val mutedPost = createSamplePost(id = "muted", text = "secret keyword").copy(accountType = accountType)
            val focalPost = createSamplePost(id = "focal", text = "secret keyword").copy(accountType = accountType)
            val gap =
                UiTimelineV2.Gap(
                    statusKey = MicroBlogKey("gap-1", "sampleHost"),
                    createdAt = Instant.fromEpochSeconds(1_700_000_000L).toUi(),
                    nextKey = "cursor-1",
                )

            val mutedStatusId = DbStatus.createId(accountType = accountType, statusKey = mutedPost.statusKey)
            val mutedSourceHash = checkNotNull(mutedPost.translationPayload()).sourceHash("fake")
            val mutedTranslation =
                DbTranslation(
                    entityType = TranslationEntityType.Status,
                    entityKey = mutedStatusId,
                    targetLanguage = "en",
                    sourceHash = mutedSourceHash,
                    status = TranslationStatus.Completed,
                    updatedAt = 1L,
                    payload = TranslationPayload(content = "translated muted".toUiPlainText()),
                )
            val cachedMuted =
                TimelinePageItem(
                    identity =
                        DbTimelinePageIdentity(
                            statusId = mutedStatusId,
                            sortId = 2L,
                            messageRenderHash = null,
                            contentRevision = 1L,
                        ),
                    baseItem = mutedPost,
                    translationsByStatusId = mapOf(mutedStatusId to listOf(mutedTranslation)),
                )
            val translationOptions =
                TranslationDisplayOptions(
                    translationEnabled = true,
                    autoDisplayEnabled = true,
                    providerCacheKey = "fake",
                    targetLanguage = "en",
                )
            val visibility =
                TimelineVisibility(
                    filters = listOf(KeywordFilterPattern(keyword = "secret", isRegex = false)),
                    config = TimelineFilterConfig(),
                    mxgaEnabled = false,
                    mxgaSnapshot = MxgaSnapshot(),
                    platformRegistry = testPlatformRegistry(),
                )
            val gapActivity = MutableStateFlow(GapInteractionState())
            val windowStage =
                object : TimelineWindowStage<Unit> {
                    override val inputFlow: Flow<Unit> = flowOf(Unit)

                    override suspend fun transform(
                        items: List<IndexedTimelineItem>,
                        input: Unit,
                    ): List<IndexedTimelineItem> {
                        events.add("window:${items.size}")
                        return items
                    }
                }
            val transformStage =
                CustomItemTransformStage { item ->
                    events.add("transform:${item.statusKey.id}")
                    item
                }
            val overlayStage =
                object : TimelineItemStage<Long> {
                    override val inputFlow: Flow<Long> = service.overlayRevision

                    override suspend fun apply(
                        item: UiTimelineV2,
                        input: Long,
                    ): UiTimelineV2 {
                        events.add("overlay:${item.statusKey.id}")
                        return item.attachPluginWidgets(service)
                    }
                }
            val filterStage =
                object : TimelineFilterStage<TimelineVisibility> {
                    override val inputFlow: Flow<TimelineVisibility> = flowOf(visibility)

                    override suspend fun isVisible(
                        item: UiTimelineV2,
                        input: TimelineVisibility,
                    ): Boolean {
                        val translatedNote =
                            if (item is UiTimelineV2.Post && item.statusKey.id == "muted") {
                                ":${item.content.translation?.raw}"
                            } else {
                                ""
                            }
                        events.add("filter:${item.statusKey.id}$translatedNote")
                        return input.isVisible(item)
                    }
                }
            val pipeline =
                TimelineContentPipeline(
                    enricherHub = TimelineEnricherHub(listOf(pluginEnricher)),
                    translationStage = TranslationMaterializeStage(flowOf(translationOptions)),
                    baseOverlayStages = listOf(GapInteractionStage(gapActivity) { _, _, _ -> }),
                    filterStages = listOf(filterStage, GapPolicyFilterStage(flowOf(false))),
                    windowStages = listOf(windowStage),
                    itemTransformStages = listOf(transformStage),
                    overlayStages = listOf(overlayStage),
                    anchorGuard = AnchorGuard { it.statusKey == focalPost.statusKey },
                )
            val rawRecords =
                listOf(
                    TimelineRecord.Raw(normalPost),
                    TimelineRecord.Cached(cachedMuted),
                    TimelineRecord.Raw(focalPost),
                    TimelineRecord.Raw(gap),
                )
            val snapshot =
                RawPagingSnapshot(
                    sourceGeneration = 1L,
                    items = ItemSnapshotList(placeholdersBefore = 0, placeholdersAfter = 0, items = rawRecords),
                    loadState = notLoadingCombinedStates(),
                )

            val processed = pipeline.process(flowOf(snapshot), UnconfinedTestDispatcher(testScheduler)).first()

            assertEquals(listOf(normalPost.statusKey, focalPost.statusKey), processed.entries.map { it.item.statusKey })
            assertEquals(listOf(normalPost.statusKey, focalPost.statusKey), service.submittedKeys)
            assertEquals(
                listOf(
                    "filter:normal",
                    "filter:muted:translated muted",
                    "filter:gap-1",
                    "window:2",
                    "transform:normal",
                    "transform:focal",
                    "submit",
                    "overlay:normal",
                    "overlay:focal",
                ),
                events,
            )
        }

    @Test
    fun overlayRevisionBumpPreservesReferentialIdentityForUntouchedItemsAndNeverResubmits() =
        runTest {
            val service = RecordingTimelineProcessorService()
            val posts = List(1_025) { index -> createSamplePost(id = "row-$index") }
            val existingCard = sampleCard(id = "existing-5")
            service.setWidgets(posts[5].statusKey, persistentListOf(existingCard))
            val pipeline =
                TimelineContentPipeline(
                    enricherHub = TimelineEnricherHub(listOf(PluginWidgetEnricher(service))),
                    overlayStages = listOf(PluginWidgetOverlayStage(service)),
                )
            val rawSnapshot =
                RawPagingSnapshot(
                    sourceGeneration = 1L,
                    items = ItemSnapshotList(0, 0, posts.map(TimelineRecord::Raw)),
                    loadState = notLoadingCombinedStates(),
                )
            val emissions = mutableListOf<ProcessedTimelineSnapshot>()
            val job =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    pipeline.process(flowOf(rawSnapshot), UnconfinedTestDispatcher(testScheduler)).toList(emissions)
                }

            assertEquals(1, emissions.size)
            assertEquals(1_025, service.submittedKeys.size)
            val submitCountAfterInitial = service.submittedKeys.size
            val submitCallsAfterInitial = service.submitCalls
            val previousPresented = emissions.single().entries.map { it.item }
            assertEquals(listOf("existing-5"), (previousPresented[5] as UiTimelineV2.Post).pluginWidgets.map { it.id })

            service.setWidgets(posts[0].statusKey, persistentListOf(sampleCard(id = "new-0")))
            service.bumpOverlayRevision()

            assertEquals(2, emissions.size)
            assertEquals(submitCountAfterInitial, service.submittedKeys.size)
            assertEquals(submitCallsAfterInitial, service.submitCalls)
            val updatedPresented = emissions.last().entries.map { it.item }
            assertEquals(listOf("new-0"), (updatedPresented[0] as UiTimelineV2.Post).pluginWidgets.map { it.id })
            assertSame(previousPresented[1], updatedPresented[1])
            assertSame(previousPresented[5], updatedPresented[5])
            job.cancel()
        }

    @Test
    fun windowStageCompactsAdjacentItemsAndFinalizesMaxCoveredRawIndex() =
        runTest {
            val posts = List(5) { index -> createSamplePost(id = "p-$index") }
            val mergingWindow =
                object : TimelineWindowStage<Unit> {
                    override val inputFlow: Flow<Unit> = flowOf(Unit)

                    override suspend fun transform(
                        items: List<IndexedTimelineItem>,
                        input: Unit,
                    ): List<IndexedTimelineItem> {
                        val first = items.first()
                        val merged = items.subList(1, 4)
                        return listOf(
                            first,
                            IndexedTimelineItem(
                                item = merged.first().item,
                                rawIndex = merged.first().rawIndex,
                                maxCoveredRawIndex = merged.last().rawIndex,
                                recordToken = merged.first().recordToken,
                            ),
                        )
                    }
                }
            val filterOutLast =
                object : TimelineFilterStage<Unit> {
                    override val inputFlow: Flow<Unit> = flowOf(Unit)

                    override suspend fun isVisible(
                        item: UiTimelineV2,
                        input: Unit,
                    ): Boolean = item.statusKey.id != "p-4"
                }
            val pipeline =
                TimelineContentPipeline(
                    enricherHub = TimelineEnricherHub(emptyList()),
                    filterStages = listOf(filterOutLast),
                    windowStages = listOf(mergingWindow),
                )
            val snapshot =
                RawPagingSnapshot(
                    sourceGeneration = 3L,
                    items = ItemSnapshotList(0, 0, posts.map(TimelineRecord::Raw)),
                    loadState = notLoadingCombinedStates(),
                )

            val processed = pipeline.process(flowOf(snapshot), UnconfinedTestDispatcher(testScheduler)).first()

            assertEquals(2, processed.entries.size)
            assertEquals(0, processed.entries[0].rawIndex)
            assertEquals(0, processed.entries[0].maxCoveredRawIndex)
            assertEquals(1, processed.entries[1].rawIndex)
            assertEquals(4, processed.entries[1].maxCoveredRawIndex)

            val middleFilter =
                object : TimelineFilterStage<Unit> {
                    override val inputFlow: Flow<Unit> = flowOf(Unit)

                    override suspend fun isVisible(
                        item: UiTimelineV2,
                        input: Unit,
                    ): Boolean = item.statusKey.id != "p-1"
                }
            val middlePipeline =
                TimelineContentPipeline(
                    enricherHub = TimelineEnricherHub(emptyList()),
                    filterStages = listOf(middleFilter),
                )
            val middleProcessed = middlePipeline.process(flowOf(snapshot), UnconfinedTestDispatcher(testScheduler)).first()
            assertEquals(listOf(0, 2, 3, 4), middleProcessed.entries.map { it.rawIndex })
            assertEquals(listOf(1, 2, 3, 4), middleProcessed.entries.map { it.maxCoveredRawIndex })
        }

    @Test
    fun gapInteractionStageUpdatesOnlyChangedGapAndPreservesUntouchedReferences() =
        runTest {
            val gapA =
                UiTimelineV2.Gap(
                    statusKey = MicroBlogKey("gap-a", "sampleHost"),
                    createdAt = Instant.fromEpochSeconds(1_700_000_000L).toUi(),
                    nextKey = "cursor-a",
                )
            val gapB =
                UiTimelineV2.Gap(
                    statusKey = MicroBlogKey("gap-b", "sampleHost"),
                    createdAt = Instant.fromEpochSeconds(1_700_000_001L).toUi(),
                    nextKey = "cursor-b",
                )
            val post = createSamplePost(id = "post-1")
            val tokenA = Any()
            val tokenB = Any()
            val gapState = MutableStateFlow(GapInteractionState(activationToken = tokenA))
            val activated = mutableListOf<Pair<String, Any?>>()
            val pipeline =
                TimelineContentPipeline(
                    enricherHub = TimelineEnricherHub(emptyList()),
                    baseOverlayStages =
                        listOf(
                            GapInteractionStage(gapState) { gap, token, onInserted ->
                                activated.add(gap.statusKey.id to token)
                                onInserted(if (token === tokenB) listOf("inserted") else emptyList())
                            },
                        ),
                )
            val snapshot =
                RawPagingSnapshot(
                    sourceGeneration = 1L,
                    items = ItemSnapshotList(0, 0, listOf(gapA, gapB, post).map(TimelineRecord::Raw)),
                    loadState = notLoadingCombinedStates(),
                )
            val emissions = mutableListOf<ProcessedTimelineSnapshot>()
            val job =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    pipeline.process(flowOf(snapshot), UnconfinedTestDispatcher(testScheduler)).toList(emissions)
                }

            val first = emissions.single().entries.map { it.item }
            gapState.value =
                GapInteractionState(
                    activity = mapOf(gapA.stableItemKey to LoadState.Loading),
                    activationToken = tokenA,
                )

            val second = emissions.last().entries.map { it.item }
            assertEquals(true, (second[0] as UiTimelineV2.Gap).loading)
            assertEquals(false, (second[1] as UiTimelineV2.Gap).loading)
            assertSame(first[1], second[1])
            assertSame(first[2], second[2])

            gapState.value =
                GapInteractionState(
                    activity = emptyMap(),
                    activationToken = tokenB,
                )
            val third = emissions.last().entries.map { it.item }
            assertSame(second[2], third[2])

            val staleInserted = mutableListOf<List<String>>()
            (second[0] as UiTimelineV2.Gap).onActivate?.invoke { staleInserted.add(it) }
            val currentInserted = mutableListOf<List<String>>()
            (third[0] as UiTimelineV2.Gap).onActivate?.invoke { currentInserted.add(it) }
            assertEquals(listOf<Pair<String, Any?>>("gap-a" to tokenA, "gap-a" to tokenB), activated)
            assertEquals(listOf(emptyList<String>()), staleInserted)
            assertEquals(listOf(listOf("inserted")), currentInserted)
            job.cancel()
        }

    @Test
    fun emptyRawSnapshotShortCircuitsSynchronouslyWithExactMetadata() =
        runTest {
            val unstartedDispatcher = StandardTestDispatcher(testScheduler)
            val expectedLoadState =
                CombinedLoadStates(
                    refresh = LoadState.Error(IllegalStateException("boom")),
                    prepend = LoadState.NotLoading(endOfPaginationReached = true),
                    append = LoadState.NotLoading(endOfPaginationReached = true),
                    source = LoadStates(LoadState.NotLoading(true), LoadState.NotLoading(true), LoadState.NotLoading(true)),
                )
            val expectedContext =
                LoadStates(
                    refresh = LoadState.NotLoading(endOfPaginationReached = true),
                    prepend = LoadState.Loading,
                    append = LoadState.NotLoading(endOfPaginationReached = false),
                )
            val rawEmpty =
                RawPagingSnapshot(
                    sourceGeneration = 42L,
                    items = ItemSnapshotList(0, 0, emptyList()),
                    loadState = expectedLoadState,
                    contextLoadStates = expectedContext,
                )
            val pipeline = TimelineContentPipeline(enricherHub = TimelineEnricherHub(emptyList()))

            val emissions = mutableListOf<ProcessedTimelineSnapshot>()
            val job =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    pipeline.process(flowOf(rawEmpty), unstartedDispatcher).toList(emissions)
                }

            assertEquals(1, emissions.size)
            val out = emissions.single()
            assertEquals(42L, out.sourceGeneration)
            assertTrue(out.entries.isEmpty())
            assertSame(rawEmpty.items, out.rawSnapshotRef)
            assertEquals(expectedLoadState, out.loadState)
            assertEquals(expectedContext, out.contextLoadStates)
            job.cancel()
        }

    @Test
    fun rapidRawSnapshotEmissionsCancelStaleWorkAndOutputMatchesLatestGeneration() =
        runTest {
            val gen1Started = CompletableDeferred<Unit>()
            val gen1Cancelled = CompletableDeferred<Unit>()
            val gen1Gate = CompletableDeferred<Unit>()
            val slowStage =
                object : TimelineItemStage<Unit> {
                    override val inputFlow: Flow<Unit> = flowOf(Unit)

                    override suspend fun apply(
                        item: UiTimelineV2,
                        input: Unit,
                    ): UiTimelineV2 {
                        if (item.statusKey.id == "gen1") {
                            gen1Started.complete(Unit)
                            try {
                                gen1Gate.await()
                            } catch (cancelled: CancellationException) {
                                gen1Cancelled.complete(Unit)
                                throw cancelled
                            }
                        }
                        return item
                    }
                }
            val service = RecordingTimelineProcessorService()
            val pipeline =
                TimelineContentPipeline(
                    enricherHub = TimelineEnricherHub(listOf(PluginWidgetEnricher(service))),
                    itemTransformStages = listOf(slowStage),
                )
            val rawSnapshots = MutableSharedFlow<RawPagingSnapshot>(extraBufferCapacity = 4)
            val emissions = mutableListOf<ProcessedTimelineSnapshot>()
            val job =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    pipeline.process(rawSnapshots, StandardTestDispatcher(testScheduler)).toList(emissions)
                }

            val gen1Snapshot =
                RawPagingSnapshot(
                    sourceGeneration = 1L,
                    items = ItemSnapshotList(0, 0, listOf(TimelineRecord.Raw(createSamplePost(id = "gen1")))),
                    loadState = notLoadingCombinedStates(appendEnd = false),
                )
            val gen2LoadState = notLoadingCombinedStates(appendEnd = true)
            val gen2Context = LoadStates(LoadState.NotLoading(true), LoadState.NotLoading(true), LoadState.NotLoading(true))
            val gen2Snapshot =
                RawPagingSnapshot(
                    sourceGeneration = 2L,
                    items = ItemSnapshotList(0, 0, listOf(TimelineRecord.Raw(createSamplePost(id = "gen2")))),
                    loadState = gen2LoadState,
                    contextLoadStates = gen2Context,
                )

            rawSnapshots.tryEmit(gen1Snapshot)
            runCurrent()
            assertTrue(gen1Started.isCompleted)

            rawSnapshots.tryEmit(gen2Snapshot)
            runCurrent()

            assertTrue(gen1Cancelled.isCompleted)
            assertEquals(listOf(MicroBlogKey("gen2", "sampleHost")), service.submittedKeys)
            assertEquals(1, emissions.size)
            val latest = emissions.single()
            assertEquals(2L, latest.sourceGeneration)
            assertEquals(listOf("gen2"), latest.entries.map { it.item.statusKey.id })
            assertSame(gen2Snapshot.items, latest.rawSnapshotRef)
            assertEquals(gen2LoadState, latest.loadState)
            assertEquals(gen2Context, latest.contextLoadStates)
            job.cancel()
        }

    @Test
    fun cancelledNonSuspendingPassStopsLoopBeforeEnricherSubmit() =
        runTest {
            val service = RecordingTimelineProcessorService()
            val visited = mutableListOf<String>()
            lateinit var collectorJob: Job
            val cancellingNonSuspendingStage =
                object : TimelineItemStage<Unit> {
                    override val inputFlow: Flow<Unit> = flowOf(Unit)

                    override suspend fun apply(
                        item: UiTimelineV2,
                        input: Unit,
                    ): UiTimelineV2 {
                        visited.add(item.statusKey.id)
                        if (item.statusKey.id == "first") {
                            collectorJob.cancel()
                        }
                        return item
                    }
                }
            val pipeline =
                TimelineContentPipeline(
                    enricherHub = TimelineEnricherHub(listOf(PluginWidgetEnricher(service))),
                    itemTransformStages = listOf(cancellingNonSuspendingStage),
                )
            val snapshot =
                RawPagingSnapshot(
                    sourceGeneration = 1L,
                    items =
                        ItemSnapshotList(
                            0,
                            0,
                            listOf("first", "second", "third").map { TimelineRecord.Raw(createSamplePost(id = it)) },
                        ),
                    loadState = notLoadingCombinedStates(),
                )
            val emissions = mutableListOf<ProcessedTimelineSnapshot>()
            collectorJob =
                launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.LAZY) {
                    pipeline.process(flowOf(snapshot), UnconfinedTestDispatcher(testScheduler)).toList(emissions)
                }

            collectorJob.start()
            collectorJob.join()
            assertEquals(listOf("first"), visited)
            assertTrue(service.submittedKeys.isEmpty())
            assertTrue(emissions.isEmpty())
        }

    @Test
    fun observeItemsReusesSameEnricherAndOverlayStagesForNonPagedStatusContextHeader() =
        runTest {
            val service = RecordingTimelineProcessorService()
            val parent = createSamplePost(id = "parent")
            val focalWithStaleWidget = createSamplePost(id = "focal").copy(pluginWidgets = persistentListOf(sampleCard("stale")))
            val pipeline = TimelinePipelineFactory.createPluginOverlayOnly(service)

            val emissions = mutableListOf<ImmutableList<UiTimelineV2>>()
            val job =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    pipeline
                        .observeItems(flowOf(listOf(parent, focalWithStaleWidget)), UnconfinedTestDispatcher(testScheduler))
                        .toList(emissions)
                }

            assertEquals(1, emissions.size)
            assertEquals(listOf(parent.statusKey, focalWithStaleWidget.statusKey), service.submittedKeys)
            assertTrue(service.submittedPosts.all { it.pluginWidgets.isEmpty() })

            service.resetSubmissions()
            service.bumpProcessingRevision()
            assertEquals(listOf(parent.statusKey, focalWithStaleWidget.statusKey), service.submittedKeys)
            assertTrue(service.submittedPosts.all { it.pluginWidgets.isEmpty() })

            val previous = emissions.last()
            service.resetSubmissions()
            val tenCards = List(10) { idx -> sampleCard("card-$idx") }.toImmutableList()
            service.setWidgets(focalWithStaleWidget.statusKey, tenCards)
            service.bumpOverlayRevision()

            assertTrue(service.submittedKeys.isEmpty())
            val updated = emissions.last()
            assertSame(previous[0], updated[0])
            assertEquals(8, (updated[1] as UiTimelineV2.Post).pluginWidgets.size)
            assertEquals((0 until 8).map { "card-$it" }, (updated[1] as UiTimelineV2.Post).pluginWidgets.map { it.id })
            job.cancel()
        }
}

private fun notLoadingCombinedStates(appendEnd: Boolean = false): CombinedLoadStates {
    val loadStates =
        LoadStates(
            refresh = LoadState.NotLoading(endOfPaginationReached = false),
            prepend = LoadState.NotLoading(endOfPaginationReached = true),
            append = LoadState.NotLoading(endOfPaginationReached = appendEnd),
        )
    return CombinedLoadStates(
        refresh = loadStates.refresh,
        prepend = loadStates.prepend,
        append = loadStates.append,
        source = loadStates,
    )
}

private fun sampleCard(id: String): UiPluginWidgetCard =
    UiPluginWidgetCard(
        pluginId = "plugin-1",
        pluginName = "Plugin",
        pluginIconPath = null,
        id = id,
        title = "Card $id",
        accentTone = UiWidgetTone.Neutral,
        body = persistentListOf(),
    )

private class RecordingTimelineProcessorService(
    private val onSubmit: () -> Unit = {},
) : TimelineProcessorService {
    private val processing = MutableStateFlow(0L)
    override val processingRevision: StateFlow<Long> = processing.asStateFlow()
    private val overlay = MutableStateFlow(0L)
    override val overlayRevision: StateFlow<Long> = overlay.asStateFlow()
    private val widgets = mutableMapOf<MicroBlogKey, ImmutableList<UiPluginWidgetCard>>()

    val submittedPosts = mutableListOf<UiTimelineV2.Post>()
    val submittedKeys = mutableListOf<MicroBlogKey>()
    var submitCalls = 0

    override fun submitPosts(posts: List<UiTimelineV2.Post>) {
        onSubmit()
        submitCalls += 1
        submittedPosts.addAll(posts)
        posts.forEach { submittedKeys.add(it.statusKey) }
    }

    override fun widgetsForPost(post: UiTimelineV2.Post): ImmutableList<UiPluginWidgetCard> = widgets[post.statusKey] ?: persistentListOf()

    override fun refreshPostPlugin(
        post: UiTimelineV2.Post,
        pluginId: String,
    ) = Unit

    override fun toggleCollapsible(
        postEntityKey: String,
        pluginId: String,
        cardId: String,
        collapsibleId: String,
    ) = Unit

    override fun clearPlugin(pluginId: String) = Unit

    fun setWidgets(
        key: MicroBlogKey,
        cards: ImmutableList<UiPluginWidgetCard>,
    ) {
        widgets[key] = cards
    }

    fun resetSubmissions() {
        submittedPosts.clear()
        submittedKeys.clear()
        submitCalls = 0
    }

    fun bumpProcessingRevision() {
        processing.update { it + 1L }
    }

    fun bumpOverlayRevision() {
        overlay.update { it + 1L }
    }
}
