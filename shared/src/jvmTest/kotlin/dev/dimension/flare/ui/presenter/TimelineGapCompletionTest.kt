package dev.dimension.flare.ui.presenter

import androidx.paging.ExperimentalPagingApi
import androidx.paging.LoadType
import androidx.paging.PagingConfig
import androidx.paging.PagingState
import androidx.room3.Room
import app.cash.molecule.RecompositionMode
import app.cash.molecule.moleculeFlow
import dev.dimension.flare.common.InAppNotification
import dev.dimension.flare.common.Message
import dev.dimension.flare.common.TestFormatter
import dev.dimension.flare.common.onSuccess
import dev.dimension.flare.createTestFileSystem
import dev.dimension.flare.createTestRootPath
import dev.dimension.flare.data.database.app.AppDatabase
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.cache.connect
import dev.dimension.flare.data.database.cache.mapper.saveToDatabase
import dev.dimension.flare.data.database.createDatabaseDriver
import dev.dimension.flare.data.datasource.microblog.MixedRemoteMediator
import dev.dimension.flare.data.datasource.microblog.paging.CacheableRemoteLoader
import dev.dimension.flare.data.datasource.microblog.paging.OffsetFromStartPagingKey
import dev.dimension.flare.data.datasource.microblog.paging.PagingRequest
import dev.dimension.flare.data.datasource.microblog.paging.PagingResult
import dev.dimension.flare.data.datasource.microblog.paging.RetainedRefreshAnchor
import dev.dimension.flare.data.datasource.microblog.paging.TimelineDbPageCache
import dev.dimension.flare.data.datasource.microblog.paging.TimelinePageItem
import dev.dimension.flare.data.datasource.microblog.paging.TimelinePagingMapper
import dev.dimension.flare.data.datasource.microblog.paging.TimelineRemoteMediator
import dev.dimension.flare.data.datastore.AppDataStore
import dev.dimension.flare.data.io.OkioFileStorage
import dev.dimension.flare.data.model.tab.TimelineMergePolicy
import dev.dimension.flare.data.model.tab.TimelineResolver
import dev.dimension.flare.data.repository.LocalFilterRepository
import dev.dimension.flare.data.repository.LoginExpiredException
import dev.dimension.flare.data.repository.MxgaRepository
import dev.dimension.flare.data.repository.SettingsRepository
import dev.dimension.flare.data.translation.NoopPreTranslationService
import dev.dimension.flare.data.translation.PreTranslationService
import dev.dimension.flare.deleteTestRootPath
import dev.dimension.flare.di.startKoin
import dev.dimension.flare.di.testSingle
import dev.dimension.flare.memoryDatabaseBuilder
import dev.dimension.flare.model.AccountType
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.model.PlatformRegistry
import dev.dimension.flare.testPlatformRegistry
import dev.dimension.flare.testPlatformRuntimeData
import dev.dimension.flare.ui.humanizer.PlatformFormatter
import dev.dimension.flare.ui.model.ClickEvent
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.UiTranslatableText
import dev.dimension.flare.ui.presenter.home.TimelinePresenter
import dev.dimension.flare.ui.render.toUi
import dev.dimension.flare.ui.render.toUiPlainText
import dev.dimension.flare.unavailableAccountService
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalPagingApi::class, ExperimentalCoroutinesApi::class)
class TimelineGapCompletionTest {
    @Test
    fun workerPresenterDeliversSuccessOnMainAndIgnoresConcurrentActivation() = completion(fail = false)

    @Test
    fun workerPresenterDeliversFailureOnMainAndReportsExpiredLogin() = completion(fail = true)

    @Test
    fun cancelingThePresenterReleasesThePendingButtonOnMain() = completion(fail = false, canceled = true)

    @Test
    fun openingAGapInvalidatesThePublishedStartupBookmarkBeforeLoading() = completion(fail = false, pendingBookmark = true)

    @Test
    fun gapLoadRetainsSuccessorWhenPagingAnchorStaysAboveGap() =
        gapWindowRetention(
            mergePolicy = null,
            keepGapOpen = true,
            accessUpperItemDuringFlight = false,
        )

    @Test
    fun mixedGapLoadRetainsSuccessorEvenWhenUpperItemAccessedDuringLoad() =
        gapWindowRetention(
            mergePolicy = TimelineMergePolicy.TimePerPage,
            keepGapOpen = true,
            accessUpperItemDuringFlight = true,
        )

    @Test
    fun timeMixedGapLoadRetainsSuccessorEvenWhenUpperItemAccessedDuringLoad() =
        gapWindowRetention(
            mergePolicy = TimelineMergePolicy.Time,
            keepGapOpen = true,
            accessUpperItemDuringFlight = true,
        )

    @Test
    fun closingGapLoadRetainsSuccessorWhenFullPageClosesGap() =
        gapWindowRetention(
            mergePolicy = null,
            keepGapOpen = false,
            accessUpperItemDuringFlight = true,
        )

    @Test
    fun closingGapAfterRankRebalanceRetainsSuccessor() =
        gapWindowRetention(
            mergePolicy = null,
            keepGapOpen = false,
            accessUpperItemDuringFlight = true,
            forceRebalanceOnGapClose = true,
        )

    @Test
    fun retainedRefreshAnchorSurvivesPreCommitReadAndReInvalidationUntilPresented() =
        withPresenterEnv { cache, _, _ ->
            val pagingKey = "retained-anchor-race"
            val initialPosts = (59 downTo 0).map(::post)
            cache.connect {
                saveToDatabase(
                    cache,
                    TimelinePagingMapper.toDb(
                        initialPosts,
                        pagingKey,
                        sortIds = initialPosts.indices.map { it.toLong() * 1_000_000L },
                    ),
                )
            }
            val dao = cache.pagingTimelineDao()
            val pageCache = TimelineDbPageCache()
            val initialPage = pageCache.load(cache, pagingKey, offset = 0, limit = 20)
            assertEquals(20, initialPage.size)

            val beforeRev = requireNotNull(dao.getTimelineRevision(pagingKey))
            val deepTargetId =
                TimelinePagingMapper
                    .toDb(listOf(initialPosts[45]), pagingKey)
                    .single()
                    .timeline
                    ._id
            val preCommitAnchor = RetainedRefreshAnchor(deepTargetId, minRevision = beforeRev + 1)
            pageCache.retainRefreshAnchor(preCommitAnchor)

            // A concurrent WAL read seeing the pre-commit revision must not use or consume the anchor.
            val refreshKey = OffsetFromStartPagingKey.Refresh(limit = 22, anchorId = initialPage[0].identity.timelineId, anchorPosition = 0)
            val preCommitRead = pageCache.load(cache, pagingKey, offset = 0, limit = 22, refreshKey = refreshKey)
            assertEquals(22, preCommitRead.size)
            pageCache.markRefreshPresented()

            // After the gap commit advances DbTimelineRevision, the anchor expands the refresh window.
            cache.connect {
                saveToDatabase(
                    cache,
                    TimelinePagingMapper.toDb(listOf(post(999)), pagingKey, sortIds = listOf(-1_000_000L)),
                )
            }
            val postCommitFirst = pageCache.load(cache, pagingKey, offset = 0, limit = 22, refreshKey = refreshKey)
            assertTrue(postCommitFirst.any { it.identity.timelineId == deepTargetId })

            // If a rapid re-invalidation cancels the first refresh before presentation, a second refresh still retains the anchor.
            val postCommitSecond = pageCache.load(cache, pagingKey, offset = 0, limit = 22, refreshKey = refreshKey)
            assertTrue(postCommitSecond.any { it.identity.timelineId == deepTargetId })

            // Once presented, the anchor is consumed and subsequent refreshes fall back to refreshKey.
            pageCache.markRefreshPresented()
            val afterPresentation = pageCache.load(cache, pagingKey, offset = 0, limit = 22, refreshKey = refreshKey)
            assertTrue(afterPresentation.none { it.identity.timelineId == deepTargetId })

            // Revoking a rolled-back anchor removes it completely.
            val rolledBack = RetainedRefreshAnchor(deepTargetId, minRevision = null)
            pageCache.retainRefreshAnchor(rolledBack)
            pageCache.revokeRefreshAnchor(rolledBack)
            val afterRollback = pageCache.load(cache, pagingKey, offset = 0, limit = 22, refreshKey = refreshKey)
            assertTrue(afterRollback.none { it.identity.timelineId == deepTargetId })
        }

    private fun gapWindowRetention(
        mergePolicy: TimelineMergePolicy?,
        keepGapOpen: Boolean,
        accessUpperItemDuringFlight: Boolean,
        forceRebalanceOnGapClose: Boolean = false,
    ) = withPresenterEnv { cache, scope, _ ->
        val enteredGapLoad = CompletableDeferred<Unit>()
        val releaseGapLoad = CompletableDeferred<Unit>()
        try {
            var phase = 0

            fun pagedSource(
                key: String,
                oldRange: IntProgression,
                headRange: IntProgression,
                gapRange: IntProgression,
            ): CacheableRemoteLoader<UiTimelineV2> =
                object : CacheableRemoteLoader<UiTimelineV2> {
                    override val pagingKey = key
                    override val canJoinTimeline = true

                    override suspend fun load(
                        pageSize: Int,
                        request: PagingRequest,
                    ): PagingResult<UiTimelineV2> =
                        when {
                            request is PagingRequest.Refresh && phase == 0 -> {
                                PagingResult(data = oldRange.map(::post), nextKey = "$key-old")
                            }

                            request is PagingRequest.Refresh -> {
                                PagingResult(data = headRange.map(::post), nextKey = "$key-gap-1")
                            }

                            else -> {
                                enteredGapLoad.complete(Unit)
                                releaseGapLoad.await()
                                PagingResult(
                                    data = gapRange.map(::post),
                                    nextKey = if (keepGapOpen) "$key-gap-2" else null,
                                )
                            }
                        }
                }

            val primarySource = pagedSource("gap-window-primary", 199 downTo 170, 409 downTo 400, 399 downTo 380)
            val secondarySource = pagedSource("gap-window-secondary", 169 downTo 160, 414 downTo 410, 379 downTo 365)
            val loader: CacheableRemoteLoader<UiTimelineV2> =
                if (mergePolicy != null) {
                    MixedRemoteMediator(cache, listOf(primarySource, secondarySource), mergePolicy)
                } else {
                    primarySource
                }
            val seed = TimelineRemoteMediator(loader, cache, false, retainHistory = true)
            val state = PagingState<OffsetFromStartPagingKey, TimelinePageItem>(emptyList(), null, PagingConfig(20), 0)
            seed.load(LoadType.REFRESH, state)
            phase = 1
            seed.load(LoadType.REFRESH, state)

            if (forceRebalanceOnGapClose) {
                // Compress sortIds right above the gap into negative values with a 1-step gap so
                // savePreservingOrder must rebalance the entire table before deleting the closing gap.
                cache.connect {
                    val dao = cache.pagingTimelineDao()
                    val rows = dao.getByPagingKey(loader.pagingKey)
                    dao.insertAll(rows.mapIndexed { index, row -> row.copy(sortId = -100L + index) })
                }
            }

            val presenter = TimelinePresenter(tabId = "home", loader = flowOf(loader), isHomeTimeline = true)
            val models = MutableStateFlow<dev.dimension.flare.ui.presenter.home.TimelineState?>(null)
            scope.launch(Dispatchers.Main) {
                moleculeFlow(RecompositionMode.Immediate) { presenter.body() }.collect { models.value = it }
            }

            val initial =
                withTimeout(10_000) {
                    models.filterNotNull().first { model ->
                        val items = model.listState as? dev.dimension.flare.common.PagingState.Success ?: return@first false
                        val gapIndex = (0 until items.itemCount).firstOrNull { items.peek(it) is UiTimelineV2.Gap } ?: return@first false
                        gapIndex + 1 < items.itemCount
                    }
                }
            withContext(Dispatchers.Main) { initial.reading?.restorationFinished() }
            val initialList = initial.listState as dev.dimension.flare.common.PagingState.Success
            val gapIndex = (0 until initialList.itemCount).first { initialList.peek(it) is UiTimelineV2.Gap }
            val gap = initialList.peek(gapIndex) as UiTimelineV2.Gap
            val successorKey = requireNotNull(initialList.peek(gapIndex + 1)?.stableItemKey)
            val upperIndex = (gapIndex - 2).coerceAtLeast(0)

            // Simulate iOS orderedVisibleIndexPathsForPaging: the top visible item above the gap is accessed last.
            withContext(Dispatchers.Main) {
                initialList[gapIndex - 1]
                initialList[gapIndex]
                initialList[gapIndex + 1]
                initialList[upperIndex]
            }

            val inserted = CompletableDeferred<List<String>>()
            withContext(Dispatchers.Main) {
                gap.onActivate!!.invoke { keys -> inserted.complete(keys) }
            }
            withTimeout(5_000) { enteredGapLoad.await() }

            if (accessUpperItemDuringFlight) {
                // Simulate a loading-state reconfigure or background UI pass accessing the item above the gap while network is in flight.
                val loadingModel =
                    withTimeout(5_000) {
                        models.filterNotNull().first { model ->
                            val items = model.listState as? dev.dimension.flare.common.PagingState.Success ?: return@first false
                            (0 until items.itemCount).any { (items.peek(it) as? UiTimelineV2.Gap)?.loading == true }
                        }
                    }
                withContext(Dispatchers.Main) {
                    val loadingList = loadingModel.listState as dev.dimension.flare.common.PagingState.Success
                    loadingList[upperIndex]
                }
            }

            releaseGapLoad.complete(Unit)
            val insertedKeys = withTimeout(5_000) { inserted.await() }
            assertTrue(insertedKeys.size >= 20, "Expected at least a full page of gap posts, got ${insertedKeys.size}")

            val updated =
                withTimeout(10_000) {
                    models.filterNotNull().first { model ->
                        val items = model.listState as? dev.dimension.flare.common.PagingState.Success ?: return@first false
                        val keys = (0 until items.itemCount).mapNotNull { items.peek(it)?.stableItemKey }.toSet()
                        insertedKeys.first() in keys &&
                            (0 until items.itemCount).none { (items.peek(it) as? UiTimelineV2.Gap)?.loading == true }
                    }
                }
            val updatedList = updated.listState as dev.dimension.flare.common.PagingState.Success
            val updatedKeys = (0 until updatedList.itemCount).mapNotNull { updatedList.peek(it)?.stableItemKey }
            assertTrue(
                successorKey in updatedKeys,
                "Gap refresh window must retain successor $successorKey after inserting ${insertedKeys.size} posts " +
                    "(itemCount=${updatedList.itemCount}, gapIndex=$gapIndex, upperIndex=$upperIndex)",
            )
            if (keepGapOpen) {
                assertTrue(
                    (0 until updatedList.itemCount).any { updatedList.peek(it) is UiTimelineV2.Gap },
                    "Gap refresh window must retain the updated Gap row after inserting ${insertedKeys.size} posts",
                )
            }
        } finally {
            releaseGapLoad.complete(Unit)
        }
    }

    private fun completion(
        fail: Boolean,
        canceled: Boolean = false,
        pendingBookmark: Boolean = false,
    ) = withPresenterEnv { cache, scope, notified ->
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            var response = PagingResult<UiTimelineV2>(listOf(post(10)))
            var filling = false
            val requests = AtomicInteger()
            val loader =
                object : CacheableRemoteLoader<UiTimelineV2> {
                    override val pagingKey = "completion"

                    override suspend fun load(
                        pageSize: Int,
                        request: PagingRequest,
                    ): PagingResult<UiTimelineV2> {
                        if (filling) {
                            requests.incrementAndGet()
                            entered.complete(Unit)
                            release.await()
                            if (fail) throw LoginExpiredException(MicroBlogKey("me", "example.invalid"), "xQt")
                            return PagingResult(listOf(post(2)))
                        }
                        return response
                    }
                }
            val seed = TimelineRemoteMediator(loader, cache, false, retainHistory = true)
            val state = PagingState<OffsetFromStartPagingKey, TimelinePageItem>(emptyList(), null, PagingConfig(20), 0)
            seed.load(LoadType.REFRESH, state)
            response = PagingResult(listOf(post(1)), nextKey = "gap")
            seed.load(LoadType.REFRESH, state)
            val presenter = TimelinePresenter(tabId = "home", loader = flowOf(loader), isHomeTimeline = true)
            val displayedGap = CompletableDeferred<UiTimelineV2.Gap>()
            val startupReading = CompletableDeferred<TimelineReadingState>()
            scope.launch(Dispatchers.Main) {
                moleculeFlow(RecompositionMode.Immediate) { presenter.body() }.collect { model ->
                    model.listState.onSuccess {
                        model.reading
                            ?.takeIf { reading -> reading.restorePosition?.let { it.index < itemCount } == true }
                            ?.let { reading ->
                                if (pendingBookmark) startupReading.complete(reading) else reading.restorationFinished()
                            }
                        (0 until itemCount).mapNotNull { peek(it) as? UiTimelineV2.Gap }.firstOrNull()?.let { displayedGap.complete(it) }
                    }
                }
            }
            val gap = withTimeout(10_000) { displayedGap.await() }
            val publishedReading = if (pendingBookmark) withTimeout(10_000) { startupReading.await() } else null
            filling = true
            val uiThread = withContext(Dispatchers.Main) { Thread.currentThread() }
            val callback = CompletableDeferred<Pair<Thread, List<String>>>()
            val duplicate = CompletableDeferred<Unit>()
            withContext(Dispatchers.IO) {
                gap.onActivate!!.invoke { keys -> callback.complete(Thread.currentThread() to keys) }
            }
            withTimeout(5_000) { entered.await() }
            if (publishedReading != null) {
                assertNull(publishedReading.restorePosition, "A native list still holding this model must skip its startup bookmark")
            }
            withContext(Dispatchers.Main) { gap.onActivate!!.invoke { duplicate.complete(Unit) } }
            if (canceled) scope.cancel() else release.complete(Unit)
            val delivered = withTimeout(5_000) { callback.await() }
            assertSame(uiThread, delivered.first)
            assertEquals(fail || canceled, delivered.second.isEmpty())
            assertEquals(1, requests.get())
            assertTrue(!duplicate.isCompleted)
            if (fail) {
                val notification = withTimeout(5_000) { notified.await() }
                assertSame(uiThread, notification.first)
                assertEquals(Message.LoginExpired, notification.second)
            }
        } finally {
            release.complete(Unit)
        }
    }

    private fun withPresenterEnv(block: suspend (CacheDatabase, CoroutineScope, CompletableDeferred<Pair<Thread, Message>>) -> Unit) =
        runBlocking {
            val main = Executors.newSingleThreadExecutor { Thread(it, "timeline-ui") }.asCoroutineDispatcher()
            Dispatchers.setMain(main)
            val root = createTestRootPath()
            val storage = OkioFileStorage(createTestFileSystem(), root)
            val cache =
                Room
                    .memoryDatabaseBuilder<CacheDatabase>()
                    .setDriver(createDatabaseDriver())
                    .setQueryCoroutineContext(Dispatchers.IO)
                    .build()
            val app =
                Room
                    .memoryDatabaseBuilder<AppDatabase>()
                    .setDriver(createDatabaseDriver())
                    .setQueryCoroutineContext(Dispatchers.IO)
                    .build()
            val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            try {
                val appData = AppDataStore(storage)
                appData.appSettingsStore.updateData {
                    it.copy(rememberHomeTimelinePosition = true, refreshHomeTimelineOnLaunch = false, mxgaEnabled = false)
                }
                val settings =
                    SettingsRepository(storage, appData, TimelineResolver(testPlatformRuntimeData(), unavailableAccountService()), cache)
                val notified = CompletableDeferred<Pair<Thread, Message>>()
                val notifications =
                    object : InAppNotification {
                        override fun onProgress(
                            message: Message,
                            progress: Int,
                            total: Int,
                        ) = Unit

                        override fun onSuccess(message: Message) = Unit

                        override fun onError(
                            message: Message,
                            throwable: Throwable,
                        ) {
                            notified.complete(Thread.currentThread() to message)
                        }
                    }
                startKoin {
                    modules(
                        module {
                            testSingle { cache }
                            testSingle { appData }
                            testSingle { settings }
                            testSingle<CoroutineScope> { scope }
                            testSingle<PreTranslationService> { NoopPreTranslationService }
                            testSingle { LocalFilterRepository(app, scope) }
                            testSingle { MxgaRepository(storage, settings, scope) }
                            testSingle<PlatformRegistry> { testPlatformRegistry() }
                            testSingle<InAppNotification> { notifications }
                            testSingle<PlatformFormatter> { TestFormatter() }
                        },
                    )
                }
                block(cache, scope, notified)
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
                stopKoin()
                cache.close()
                app.close()
                Dispatchers.resetMain()
                main.close()
                deleteTestRootPath(root)
            }
        }

    private fun post(id: Int) =
        UiTimelineV2.Post(
            platformId = "xQt",
            images = persistentListOf(),
            sensitive = false,
            contentWarning = null,
            user = null,
            content = UiTranslatableText("Post $id".toUiPlainText()),
            actions = persistentListOf(),
            poll = null,
            statusKey = MicroBlogKey(id.toString(), "example.invalid"),
            card = null,
            createdAt = Instant.fromEpochMilliseconds(id.toLong()).toUi(),
            references = persistentListOf(),
            clickEvent = ClickEvent.Noop,
            accountType = AccountType.Guest,
        )
}
