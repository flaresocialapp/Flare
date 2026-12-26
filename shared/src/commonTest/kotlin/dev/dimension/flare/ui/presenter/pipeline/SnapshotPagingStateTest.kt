package dev.dimension.flare.ui.presenter.pipeline

import androidx.paging.CombinedLoadStates
import androidx.paging.ItemSnapshotList
import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import dev.dimension.flare.common.PagingItems
import dev.dimension.flare.common.PagingState
import dev.dimension.flare.common.TestFormatter
import dev.dimension.flare.di.startKoin
import dev.dimension.flare.di.testSingle
import dev.dimension.flare.ui.humanizer.PlatformFormatter
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.createSamplePost
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import androidx.paging.PagingState as AndroidPagingState

@OptIn(ExperimentalCoroutinesApi::class)
class SnapshotPagingStateTest {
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
    fun accessingLastPresentedItemWhenTailIsFilteredPrefetchesLastRawIndex() =
        withMainDispatcher {
            val rawRecords = List(20) { index -> rawRecord("post-$index") }
            val loadedKeys = mutableListOf<String>()
            val pager =
                Pager(
                    config =
                        PagingConfig(
                            pageSize = 20,
                            initialLoadSize = 20,
                            prefetchDistance = 1,
                            enablePlaceholders = false,
                        ),
                    pagingSourceFactory = {
                        object : PagingSource<String, TimelineRecord>() {
                            override fun getRefreshKey(state: AndroidPagingState<String, TimelineRecord>): String? = null

                            override suspend fun load(params: LoadParams<String>): LoadResult<String, TimelineRecord> =
                                when (params) {
                                    is LoadParams.Refresh -> {
                                        LoadResult.Page(
                                            data = rawRecords,
                                            prevKey = "prev",
                                            nextKey = "next",
                                        )
                                    }

                                    is LoadParams.Prepend -> {
                                        loadedKeys += params.key
                                        LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)
                                    }

                                    is LoadParams.Append -> {
                                        loadedKeys += params.key
                                        LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)
                                    }
                                }
                        }
                    },
                )
            val rawItems = PagingItems<TimelineRecord>(cached = null)
            val collector = launch { rawItems.collect(pager.flow) }
            try {
                runCurrent()
                val rawSnapshot = rawItems.itemSnapshotList
                assertEquals(20, rawSnapshot.size)
                val firstPost = (rawSnapshot[0] as TimelineRecord.Raw).item
                val processed =
                    ProcessedTimelineSnapshot(
                        sourceGeneration = 1L,
                        entries =
                            persistentListOf(
                                PresentedEntry(
                                    item = firstPost,
                                    rawIndex = 0,
                                    maxCoveredRawIndex = 19,
                                ),
                            ),
                        rawSnapshotRef = rawSnapshot,
                        loadState = rawItems.loadState,
                    )
                val accessedItems = mutableListOf<UiTimelineV2>()
                val state =
                    processed.toPagingState(
                        rawItems = rawItems,
                        prefetchDistance = 1,
                        autoAdvanceStopped = false,
                        onRefreshSuspend = {},
                        onRetry = {},
                        onItemAccessed = { accessedItems += it },
                    )
                val success = assertIs<PagingState.Success.SnapshotSuccess<UiTimelineV2>>(state)

                assertEquals(firstPost, success.peek(0))
                runCurrent()
                assertTrue(loadedKeys.isEmpty())
                assertTrue(accessedItems.isEmpty())

                assertEquals(firstPost, success[0])
                runCurrent()

                assertEquals(listOf(firstPost), accessedItems)
                assertTrue("prev" in loadedKeys, "Expected raw access at index 0 to trigger prepend, got $loadedKeys")
                assertTrue("next" in loadedKeys, "Expected prefetch at index 19 to trigger append, got $loadedKeys")
            } finally {
                collector.cancelAndJoin()
            }
        }

    @Test
    fun accessingItemWithinPresentedPrefetchDistancePrefetchesLastRawIndex() =
        withMainDispatcher {
            val rawRecords = List(20) { index -> rawRecord("post-$index") }
            val loadedKeys = mutableListOf<String>()
            val pager =
                Pager(
                    config =
                        PagingConfig(
                            pageSize = 20,
                            initialLoadSize = 20,
                            prefetchDistance = 1,
                            enablePlaceholders = false,
                        ),
                    pagingSourceFactory = {
                        object : PagingSource<String, TimelineRecord>() {
                            override fun getRefreshKey(state: AndroidPagingState<String, TimelineRecord>): String? = null

                            override suspend fun load(params: LoadParams<String>): LoadResult<String, TimelineRecord> =
                                when (params) {
                                    is LoadParams.Refresh -> {
                                        LoadResult.Page(
                                            data = rawRecords,
                                            prevKey = null,
                                            nextKey = "next",
                                        )
                                    }

                                    is LoadParams.Prepend -> {
                                        loadedKeys += params.key
                                        LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)
                                    }

                                    is LoadParams.Append -> {
                                        loadedKeys += params.key
                                        LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)
                                    }
                                }
                        }
                    },
                )
            val rawItems = PagingItems<TimelineRecord>(cached = null)
            val collector = launch { rawItems.collect(pager.flow) }
            try {
                runCurrent()
                val rawSnapshot = rawItems.itemSnapshotList
                val post13 = (rawSnapshot[13] as TimelineRecord.Raw).item
                val post14 = (rawSnapshot[14] as TimelineRecord.Raw).item
                val processed =
                    ProcessedTimelineSnapshot(
                        sourceGeneration = 1L,
                        entries =
                            persistentListOf(
                                PresentedEntry(
                                    item = post13,
                                    rawIndex = 13,
                                    maxCoveredRawIndex = 13,
                                ),
                                PresentedEntry(
                                    item = post14,
                                    rawIndex = 14,
                                    maxCoveredRawIndex = 19,
                                ),
                            ),
                        rawSnapshotRef = rawSnapshot,
                        loadState = rawItems.loadState,
                    )
                val accessedItems = mutableListOf<UiTimelineV2>()
                val success =
                    assertIs<PagingState.Success.SnapshotSuccess<UiTimelineV2>>(
                        processed.toPagingState(
                            rawItems = rawItems,
                            prefetchDistance = 1,
                            autoAdvanceStopped = false,
                            onRefreshSuspend = {},
                            onRetry = {},
                            onItemAccessed = { accessedItems += it },
                        ),
                    )

                assertEquals(post13, success[0])
                runCurrent()

                assertEquals(listOf(post13), accessedItems)
                assertEquals(listOf("next"), loadedKeys)
            } finally {
                collector.cancelAndJoin()
            }
        }

    @Test
    fun autoAdvanceStopsWithEmptyWhenRemoteAppendReturnsWithoutGrowingRawSnapshot() =
        withMainDispatcher {
            val rawItems = PagingItems<TimelineRecord>(cached = null)
            val rawSnapshot = ItemSnapshotList<TimelineRecord>(0, 0, List(20) { rawRecord("filtered-$it") })
            val tracker = AutoAdvanceTracker()

            fun snapshot(
                mediatorAppend: LoadState,
                combinedAppend: LoadState,
            ): ProcessedTimelineSnapshot =
                ProcessedTimelineSnapshot(
                    sourceGeneration = 1L,
                    entries = persistentListOf(),
                    rawSnapshotRef = rawSnapshot,
                    loadState =
                        combinedLoadStates(
                            refresh = LoadState.NotLoading(endOfPaginationReached = false),
                            prepend = LoadState.NotLoading(endOfPaginationReached = true),
                            append = combinedAppend,
                            sourceAppend = LoadState.NotLoading(endOfPaginationReached = true),
                            mediatorAppend = mediatorAppend,
                        ),
                )

            val initial =
                snapshot(
                    mediatorAppend = LoadState.NotLoading(endOfPaginationReached = false),
                    combinedAppend = LoadState.NotLoading(endOfPaginationReached = false),
                )
            assertEquals(19, tracker.nextPrefetchIndex(initial, restorationBlocking = false))
            assertFalse(tracker.isNoGrowthStopped(initial))
            assertIs<PagingState.Loading<UiTimelineV2>>(
                initial.toPagingState(
                    rawItems = rawItems,
                    prefetchDistance = 1,
                    autoAdvanceStopped = tracker.isNoGrowthStopped(initial),
                    onRefreshSuspend = {},
                    onRetry = {},
                    onItemAccessed = {},
                ),
            )

            val loading =
                snapshot(
                    mediatorAppend = LoadState.Loading,
                    combinedAppend = LoadState.Loading,
                )
            assertNull(tracker.nextPrefetchIndex(loading, restorationBlocking = false))
            assertFalse(tracker.isNoGrowthStopped(loading))

            val finishedNoGrowth =
                snapshot(
                    mediatorAppend = LoadState.NotLoading(endOfPaginationReached = false),
                    combinedAppend = LoadState.NotLoading(endOfPaginationReached = false),
                )
            assertTrue(tracker.isNoGrowthStopped(finishedNoGrowth))
            assertNull(tracker.nextPrefetchIndex(finishedNoGrowth, restorationBlocking = false))
            assertIs<PagingState.Empty<UiTimelineV2>>(
                finishedNoGrowth.toPagingState(
                    rawItems = rawItems,
                    prefetchDistance = 1,
                    autoAdvanceStopped = tracker.isNoGrowthStopped(finishedNoGrowth),
                    onRefreshSuspend = {},
                    onRetry = {},
                    onItemAccessed = {},
                ),
            )
        }

    @Test
    fun autoAdvanceDoesNotStopDuringSourceToRemoteAppendHandoff() =
        withMainDispatcher {
            val rawItems = PagingItems<TimelineRecord>(cached = null)
            val rawSnapshot = ItemSnapshotList<TimelineRecord>(0, 0, List(20) { rawRecord("filtered-$it") })
            val tracker = AutoAdvanceTracker()

            fun snapshot(
                sourceAppend: LoadState,
                mediatorAppend: LoadState,
                combinedAppend: LoadState,
            ): ProcessedTimelineSnapshot =
                ProcessedTimelineSnapshot(
                    sourceGeneration = 1L,
                    entries = persistentListOf(),
                    rawSnapshotRef = rawSnapshot,
                    loadState =
                        combinedLoadStates(
                            refresh = LoadState.NotLoading(endOfPaginationReached = false),
                            prepend = LoadState.NotLoading(endOfPaginationReached = true),
                            append = combinedAppend,
                            sourceAppend = sourceAppend,
                            mediatorAppend = mediatorAppend,
                        ),
                )

            val initial =
                snapshot(
                    sourceAppend = LoadState.NotLoading(endOfPaginationReached = false),
                    mediatorAppend = LoadState.NotLoading(endOfPaginationReached = false),
                    combinedAppend = LoadState.NotLoading(endOfPaginationReached = false),
                )
            assertEquals(19, tracker.nextPrefetchIndex(initial, restorationBlocking = false))

            val sourceLoading =
                snapshot(
                    sourceAppend = LoadState.Loading,
                    mediatorAppend = LoadState.NotLoading(endOfPaginationReached = false),
                    combinedAppend = LoadState.Loading,
                )
            assertNull(tracker.nextPrefetchIndex(sourceLoading, restorationBlocking = false))
            assertFalse(tracker.isNoGrowthStopped(sourceLoading))

            val handoff =
                snapshot(
                    sourceAppend = LoadState.NotLoading(endOfPaginationReached = true),
                    mediatorAppend = LoadState.NotLoading(endOfPaginationReached = false),
                    combinedAppend = LoadState.NotLoading(endOfPaginationReached = false),
                )
            assertFalse(tracker.isNoGrowthStopped(handoff))
            assertEquals(19, tracker.nextPrefetchIndex(handoff, restorationBlocking = false))
            assertIs<PagingState.Loading<UiTimelineV2>>(
                handoff.toPagingState(
                    rawItems = rawItems,
                    prefetchDistance = 1,
                    autoAdvanceStopped = tracker.isNoGrowthStopped(handoff),
                    onRefreshSuspend = {},
                    onRetry = {},
                    onItemAccessed = {},
                ),
            )

            val mediatorLoading =
                snapshot(
                    sourceAppend = LoadState.NotLoading(endOfPaginationReached = true),
                    mediatorAppend = LoadState.Loading,
                    combinedAppend = LoadState.Loading,
                )
            assertFalse(tracker.isNoGrowthStopped(mediatorLoading))
            assertNull(tracker.nextPrefetchIndex(mediatorLoading, restorationBlocking = false))
            assertIs<PagingState.Loading<UiTimelineV2>>(
                mediatorLoading.toPagingState(
                    rawItems = rawItems,
                    prefetchDistance = 1,
                    autoAdvanceStopped = tracker.isNoGrowthStopped(mediatorLoading),
                    onRefreshSuspend = {},
                    onRetry = {},
                    onItemAccessed = {},
                ),
            )

            val mediatorNoGrowth =
                snapshot(
                    sourceAppend = LoadState.NotLoading(endOfPaginationReached = true),
                    mediatorAppend = LoadState.NotLoading(endOfPaginationReached = false),
                    combinedAppend = LoadState.NotLoading(endOfPaginationReached = false),
                )
            assertTrue(tracker.isNoGrowthStopped(mediatorNoGrowth))
            assertNull(tracker.nextPrefetchIndex(mediatorNoGrowth, restorationBlocking = false))
        }

    @Test
    fun snapshotSuccessEqualityIgnoresCallbacksAndUsesReferenceIdentity() {
        val rawItems = PagingItems<TimelineRecord>(cached = null)
        val post = createSamplePost(id = "post-0", text = "Post 0")
        val rawSnapshotA = ItemSnapshotList<TimelineRecord>(0, 0, listOf(TimelineRecord.Raw(post)))
        val rawSnapshotB = ItemSnapshotList<TimelineRecord>(0, 0, listOf(TimelineRecord.Raw(post)))
        val loadState =
            combinedLoadStates(
                refresh = LoadState.NotLoading(endOfPaginationReached = false),
                prepend = LoadState.NotLoading(endOfPaginationReached = true),
                append = LoadState.NotLoading(endOfPaginationReached = true),
                sourceAppend = LoadState.NotLoading(endOfPaginationReached = true),
            )
        val processedA =
            ProcessedTimelineSnapshot(
                sourceGeneration = 1L,
                entries = persistentListOf(PresentedEntry(post, rawIndex = 0, maxCoveredRawIndex = 0)),
                rawSnapshotRef = rawSnapshotA,
                loadState = loadState,
            )
        val processedB = processedA.copy(rawSnapshotRef = rawSnapshotB)

        val first =
            processedA.toPagingState(
                rawItems = rawItems,
                prefetchDistance = 1,
                autoAdvanceStopped = false,
                onRefreshSuspend = {},
                onRetry = {},
                onItemAccessed = {},
            )
        val second =
            processedA.toPagingState(
                rawItems = rawItems,
                prefetchDistance = 1,
                autoAdvanceStopped = false,
                onRefreshSuspend = {},
                onRetry = {},
                onItemAccessed = {},
            )
        val differentSnapshot =
            processedB.toPagingState(
                rawItems = rawItems,
                prefetchDistance = 1,
                autoAdvanceStopped = false,
                onRefreshSuspend = {},
                onRetry = {},
                onItemAccessed = {},
            )

        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertNotEquals(first, differentSnapshot)
    }

    @Test
    fun refreshSuspendWaitsForUpdatedErrorLoadStateWhenRawSnapshotRefIsUnchanged() =
        withMainDispatcher {
            var generation = 0
            val allowRefresh = CompletableDeferred<Unit>()
            val pager =
                Pager(
                    config = PagingConfig(pageSize = 2, initialLoadSize = 2, enablePlaceholders = false),
                    pagingSourceFactory = {
                        val currentGen = ++generation
                        object : PagingSource<String, TimelineRecord>() {
                            override fun getRefreshKey(state: AndroidPagingState<String, TimelineRecord>): String? = null

                            override suspend fun load(params: LoadParams<String>): LoadResult<String, TimelineRecord> {
                                if (currentGen > 1) {
                                    allowRefresh.await()
                                    return LoadResult.Error(IllegalStateException("refresh failed"))
                                }
                                return LoadResult.Page(
                                    data = listOf(rawRecord("gen-1")),
                                    prevKey = null,
                                    nextKey = null,
                                )
                            }
                        }
                    },
                )
            val rawItems = PagingItems<TimelineRecord>(cached = null)
            val collector = launch { rawItems.collect(pager.flow) }
            try {
                runCurrent()
                val gen1Snapshot = rawItems.itemSnapshotList
                val processedSnapshots =
                    MutableStateFlow<ProcessedTimelineSnapshot?>(
                        ProcessedTimelineSnapshot(
                            sourceGeneration = 1L,
                            entries =
                                persistentListOf(
                                    PresentedEntry(
                                        item = (gen1Snapshot[0] as TimelineRecord.Raw).item,
                                        rawIndex = 0,
                                        maxCoveredRawIndex = 0,
                                    ),
                                ),
                            rawSnapshotRef = gen1Snapshot,
                            loadState = rawItems.loadState,
                        ),
                    )

                val refreshJob =
                    async {
                        withTimeout(5_000) {
                            awaitProcessedRefresh(
                                rawItems = rawItems,
                                processedSnapshots = processedSnapshots,
                            )
                        }
                    }
                runCurrent()
                assertFalse(refreshJob.isCompleted)

                allowRefresh.complete(Unit)
                runCurrent()
                assertTrue(rawItems.itemSnapshotList === gen1Snapshot)
                assertIs<LoadState.Error>(rawItems.loadState.source.refresh)
                assertFalse(
                    refreshJob.isCompleted,
                    "Must wait for processed snapshot carrying the error loadState even when rawSnapshotRef is unchanged",
                )

                processedSnapshots.value =
                    processedSnapshots.value!!.copy(
                        loadState = rawItems.loadState,
                    )
                runCurrent()
                assertTrue(refreshJob.isCompleted)
                refreshJob.await()
            } finally {
                collector.cancelAndJoin()
            }
        }

    @Test
    fun staleCapturedSnapshotSuccessDoesNotFirePrefetchOrItemAccessOnNewerRawGeneration() =
        withMainDispatcher {
            val loadedKeys = mutableListOf<String>()
            val pages = MutableStateFlow<PagingData<TimelineRecord>>(PagingData.empty())
            var generation = 0
            val pager =
                Pager(
                    config =
                        PagingConfig(
                            pageSize = 20,
                            initialLoadSize = 20,
                            prefetchDistance = 1,
                            enablePlaceholders = false,
                        ),
                    pagingSourceFactory = {
                        val currentGen = ++generation
                        object : PagingSource<String, TimelineRecord>() {
                            override fun getRefreshKey(state: AndroidPagingState<String, TimelineRecord>): String? = null

                            override suspend fun load(params: LoadParams<String>): LoadResult<String, TimelineRecord> =
                                when (params) {
                                    is LoadParams.Refresh -> {
                                        LoadResult.Page(
                                            data = List(20) { index -> rawRecord("gen-$currentGen-post-$index") },
                                            prevKey = "prev-$currentGen",
                                            nextKey = "next-$currentGen",
                                        )
                                    }

                                    is LoadParams.Prepend -> {
                                        loadedKeys += params.key
                                        LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)
                                    }

                                    is LoadParams.Append -> {
                                        loadedKeys += params.key
                                        LoadResult.Page(data = emptyList(), prevKey = null, nextKey = null)
                                    }
                                }
                        }
                    },
                )
            val rawItems = PagingItems<TimelineRecord>(cached = null)
            val pagerCollector = launch { pager.flow.collect { pages.value = it } }
            val itemsCollector = launch { rawItems.collect(pages) }
            try {
                runCurrent()
                val gen1Snapshot = rawItems.itemSnapshotList
                val gen1Post = (gen1Snapshot[0] as TimelineRecord.Raw).item
                val processedGen1 =
                    ProcessedTimelineSnapshot(
                        sourceGeneration = 1L,
                        entries =
                            persistentListOf(
                                PresentedEntry(
                                    item = gen1Post,
                                    rawIndex = 0,
                                    maxCoveredRawIndex = 19,
                                ),
                            ),
                        rawSnapshotRef = gen1Snapshot,
                        loadState = rawItems.loadState,
                    )
                val accessedItems = mutableListOf<UiTimelineV2>()
                val olderSnapshot =
                    assertIs<PagingState.Success.SnapshotSuccess<UiTimelineV2>>(
                        processedGen1.toPagingState(
                            rawItems = rawItems,
                            prefetchDistance = 1,
                            autoAdvanceStopped = false,
                            onRefreshSuspend = {},
                            onRetry = {},
                            onItemAccessed = { accessedItems += it },
                        ),
                    )

                rawItems.refresh()
                runCurrent()
                val gen2Snapshot = rawItems.itemSnapshotList
                assertTrue(olderSnapshot.snapshotIdentity !== gen2Snapshot)

                assertEquals(gen1Post, olderSnapshot[0])
                runCurrent()

                assertTrue(accessedItems.isEmpty(), "Expected stale snapshot not to invoke onItemAccessed")
                assertTrue(loadedKeys.isEmpty(), "Expected stale snapshot not to trigger prefetch loads, got $loadedKeys")
            } finally {
                itemsCollector.cancelAndJoin()
                pagerCollector.cancelAndJoin()
            }
        }

    @Test
    fun resolveRawAnchorIndexMapsPresentedIndexToExactOriginRawIndex() {
        val rawIndices = listOf(1, 4, 7, 12)
        val entries =
            rawIndices.map { rawIndex ->
                PresentedEntry(
                    item = createSamplePost(id = "post-$rawIndex", text = "Post $rawIndex"),
                    rawIndex = rawIndex,
                    maxCoveredRawIndex = rawIndex,
                )
            }
        val snapshot =
            ProcessedTimelineSnapshot(
                sourceGeneration = 1L,
                entries = entries.toImmutableList(),
                rawSnapshotRef = ItemSnapshotList<TimelineRecord>(0, 0, List(15) { rawRecord("post-$it") }),
                loadState =
                    combinedLoadStates(
                        refresh = LoadState.NotLoading(endOfPaginationReached = false),
                        prepend = LoadState.NotLoading(endOfPaginationReached = true),
                        append = LoadState.NotLoading(endOfPaginationReached = true),
                        sourceAppend = LoadState.NotLoading(endOfPaginationReached = true),
                    ),
            )

        assertEquals(7, snapshot.resolveRawAnchorIndex(2))
        assertNull(snapshot.resolveRawAnchorIndex(null))
        assertNull(snapshot.resolveRawAnchorIndex(-1))
        assertNull(snapshot.resolveRawAnchorIndex(entries.size))
    }

    @Test
    fun refreshSuspendWaitsForProcessedSnapshotMatchingRefreshedRawGeneration() =
        withMainDispatcher {
            var generation = 0
            val allowRefresh = CompletableDeferred<Unit>()
            val pager =
                Pager(
                    config = PagingConfig(pageSize = 2, initialLoadSize = 2, enablePlaceholders = false),
                    pagingSourceFactory = {
                        val currentGen = ++generation
                        object : PagingSource<String, TimelineRecord>() {
                            override fun getRefreshKey(state: AndroidPagingState<String, TimelineRecord>): String? = null

                            override suspend fun load(params: LoadParams<String>): LoadResult<String, TimelineRecord> {
                                if (currentGen > 1) {
                                    allowRefresh.await()
                                }
                                return LoadResult.Page(
                                    data = listOf(rawRecord("gen-$currentGen")),
                                    prevKey = null,
                                    nextKey = null,
                                )
                            }
                        }
                    },
                )
            val rawItems = PagingItems<TimelineRecord>(cached = null)
            val collector = launch { rawItems.collect(pager.flow) }
            try {
                runCurrent()
                val gen1Snapshot = rawItems.itemSnapshotList
                val processedSnapshots =
                    MutableStateFlow<ProcessedTimelineSnapshot?>(
                        ProcessedTimelineSnapshot(
                            sourceGeneration = 1L,
                            entries =
                                persistentListOf(
                                    PresentedEntry(
                                        item = (gen1Snapshot[0] as TimelineRecord.Raw).item,
                                        rawIndex = 0,
                                        maxCoveredRawIndex = 0,
                                    ),
                                ),
                            rawSnapshotRef = gen1Snapshot,
                            loadState = rawItems.loadState,
                        ),
                    )

                val refreshJob =
                    async {
                        withTimeout(5_000) {
                            awaitProcessedRefresh(
                                rawItems = rawItems,
                                processedSnapshots = processedSnapshots,
                            )
                        }
                    }
                runCurrent()
                assertFalse(refreshJob.isCompleted)

                allowRefresh.complete(Unit)
                runCurrent()
                val gen2Snapshot = rawItems.itemSnapshotList
                assertTrue(gen2Snapshot !== gen1Snapshot)
                assertFalse(refreshJob.isCompleted, "Must wait until processed snapshot matches refreshed rawSnapshotRef")

                processedSnapshots.value =
                    ProcessedTimelineSnapshot(
                        sourceGeneration = 2L,
                        entries =
                            persistentListOf(
                                PresentedEntry(
                                    item = (gen2Snapshot[0] as TimelineRecord.Raw).item,
                                    rawIndex = 0,
                                    maxCoveredRawIndex = 0,
                                ),
                            ),
                        rawSnapshotRef = gen2Snapshot,
                        loadState = rawItems.loadState,
                    )
                runCurrent()
                assertTrue(refreshJob.isCompleted)
                refreshJob.await()
            } finally {
                collector.cancelAndJoin()
            }
        }

    private fun withMainDispatcher(block: suspend TestScope.() -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                block()
            } finally {
                Dispatchers.resetMain()
            }
        }

    private fun rawRecord(id: String): TimelineRecord.Raw = TimelineRecord.Raw(createSamplePost(id = id, text = id))

    private fun combinedLoadStates(
        refresh: LoadState,
        prepend: LoadState,
        append: LoadState,
        sourceAppend: LoadState,
        mediatorAppend: LoadState? = null,
    ): CombinedLoadStates {
        val source =
            LoadStates(
                refresh = refresh,
                prepend = prepend,
                append = sourceAppend,
            )
        val mediator =
            mediatorAppend?.let {
                LoadStates(
                    refresh = LoadState.NotLoading(endOfPaginationReached = false),
                    prepend = LoadState.NotLoading(endOfPaginationReached = true),
                    append = it,
                )
            }
        return CombinedLoadStates(
            refresh = refresh,
            prepend = prepend,
            append = append,
            source = source,
            mediator = mediator,
        )
    }
}
