package dev.dimension.flare.ui.presenter.pipeline

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.room3.Room
import app.cash.molecule.RecompositionMode
import app.cash.molecule.moleculeFlow
import dev.dimension.flare.common.PagingState
import dev.dimension.flare.common.TestFormatter
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.createDatabaseDriver
import dev.dimension.flare.data.datasource.microblog.paging.PagingRequest
import dev.dimension.flare.data.datasource.microblog.paging.PagingResult
import dev.dimension.flare.data.datasource.microblog.paging.RemoteLoader
import dev.dimension.flare.data.plugin.TimelineProcessorService
import dev.dimension.flare.di.startKoin
import dev.dimension.flare.di.testSingle
import dev.dimension.flare.memoryDatabaseBuilder
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.ui.humanizer.PlatformFormatter
import dev.dimension.flare.ui.model.UiPluginWidgetCard
import dev.dimension.flare.ui.model.UiState
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.UiWidgetNode
import dev.dimension.flare.ui.model.contentPostOrNull
import dev.dimension.flare.ui.model.createSamplePost
import dev.dimension.flare.ui.model.pluginPostEntityKey
import dev.dimension.flare.ui.model.takeSuccess
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TimelineDetailPagingTest {
    @Test
    fun rememberBoundTimelineItemsDoesNotFlashStalePostAndPreservesMemoizationAcrossSameSizeUpdates() =
        runBlocking {
            val main = Executors.newSingleThreadExecutor { Thread(it, "detail-paging-bind-test") }.asCoroutineDispatcher()
            Dispatchers.setMain(main)
            val scope = CoroutineScope(main + SupervisorJob())
            startKoin {
                modules(
                    module {
                        testSingle<PlatformFormatter> { TestFormatter() }
                    },
                )
            }
            try {
                withContext(main) {
                    withTimeout(10_000) {
                        val parent = createSamplePost(id = "parent", text = "parent")
                        val postV1 = createSamplePost(id = "focal", text = "v1")
                        val postV2 = createSamplePost(id = "focal", text = "v2")
                        val service = CountingProcessorService()
                        val pipeline = TimelinePipelineFactory.createPluginOverlayOnly(service)

                        val currentFlow = MutableStateFlow<UiState<UiTimelineV2>>(UiState.Success(postV1))
                        val headerFlow = MutableStateFlow<ImmutableList<UiTimelineV2>>(persistentListOf(parent, postV1))
                        val emissions = CopyOnWriteArrayList<Pair<UiState<UiTimelineV2>, ImmutableList<UiTimelineV2>>>()
                        val latest = MutableStateFlow<Pair<UiState<UiTimelineV2>, ImmutableList<UiTimelineV2>>?>(null)

                        scope.launch {
                            moleculeFlow(RecompositionMode.Immediate) {
                                val current by currentFlow.collectAsState()
                                val header by headerFlow.collectAsState()
                                rememberBoundTimelineItems(current, header, pipeline)
                            }.collect { pair ->
                                emissions.add(pair)
                                latest.value = pair
                            }
                        }

                        service.emitCards(parent, listOf(card("parent-card")))
                        service.emitCards(postV1, listOf(card("focal-card")))

                        val boundV1 =
                            latest
                                .filterNotNull()
                                .first { (current, header) ->
                                    current
                                        .takeSuccess()
                                        ?.contentPostOrNull()
                                        ?.pluginWidgets
                                        ?.map { it.id } == listOf("focal-card") &&
                                        header[0]
                                            .contentPostOrNull()
                                            ?.pluginWidgets
                                            ?.map { it.id } == listOf("parent-card")
                                }
                        val boundParentRef = boundV1.second[0]
                        val parentLookupsBefore = service.widgetLookupsFor(parent.statusKey)
                        val parentSubmitsBefore = service.submittedKeys.count { it == parent.statusKey }
                        val emissionsBeforeUpdate = emissions.size

                        currentFlow.value = UiState.Success(postV2)
                        headerFlow.value = persistentListOf(parent, postV2)

                        val boundV2 =
                            latest
                                .filterNotNull()
                                .first { (current, _) ->
                                    val post = current.takeSuccess()?.contentPostOrNull()
                                    post?.content?.original?.raw == "v2" &&
                                        post.pluginWidgets.map { it.id } == listOf("focal-card")
                                }
                        val emissionsAfterUpdate = emissions.drop(emissionsBeforeUpdate)
                        assertTrue(
                            emissionsAfterUpdate.none { (current, header) ->
                                current
                                    .takeSuccess()
                                    ?.contentPostOrNull()
                                    ?.content
                                    ?.original
                                    ?.raw == "v1" ||
                                    header
                                        .getOrNull(1)
                                        ?.contentPostOrNull()
                                        ?.content
                                        ?.original
                                        ?.raw == "v1"
                            },
                            "Expected no stale v1 post flash after same-size replacement",
                        )
                        assertSame(boundParentRef, boundV2.second[0])
                        assertEquals(parentSubmitsBefore, service.submittedKeys.count { it == parent.statusKey })
                        assertEquals(parentLookupsBefore, service.widgetLookupsFor(parent.statusKey))
                    }
                }
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
                stopKoin()
                Dispatchers.resetMain()
                main.close()
            }
        }

    @Test
    fun rememberDetailPagingStateFromFactoriesRecoversAfterThrowingLoaderFactoryEmission() =
        runBlocking {
            val main = Executors.newSingleThreadExecutor { Thread(it, "detail-paging-recovery-test") }.asCoroutineDispatcher()
            Dispatchers.setMain(main)
            val scope = CoroutineScope(main + SupervisorJob())
            val cacheDb =
                Room
                    .memoryDatabaseBuilder<CacheDatabase>()
                    .setDriver(createDatabaseDriver())
                    .setQueryCoroutineContext(Dispatchers.IO)
                    .build()
            startKoin {
                modules(
                    module {
                        testSingle { cacheDb }
                        testSingle<PlatformFormatter> { TestFormatter() }
                    },
                )
            }
            try {
                withContext(main) {
                    withTimeout(10_000) {
                        val recoveredPost = createSamplePost(id = "recovered", text = "ok")
                        val factoryFlow =
                            MutableStateFlow<() -> RemoteLoader<UiTimelineV2>> {
                                throw IllegalStateException("transient factory failure")
                            }
                        val states = MutableStateFlow<PagingState<UiTimelineV2>?>(null)

                        scope.launch {
                            moleculeFlow(RecompositionMode.Immediate) {
                                rememberDetailPagingStateFromFactories(loaderFactoryFlow = factoryFlow)
                            }.collect { state ->
                                states.value = state
                            }
                        }

                        states.filterNotNull().first { it is PagingState.Error }

                        factoryFlow.value = {
                            object : RemoteLoader<UiTimelineV2> {
                                override suspend fun load(
                                    pageSize: Int,
                                    request: PagingRequest,
                                ): PagingResult<UiTimelineV2> =
                                    PagingResult(
                                        data = listOf(recoveredPost),
                                        endOfPaginationReached = true,
                                    )
                            }
                        }

                        val success =
                            states
                                .filterNotNull()
                                .first { state ->
                                    state is PagingState.Success && state.itemCount == 1
                                } as PagingState.Success
                        assertEquals(recoveredPost.statusKey, success.peek(0)?.statusKey)
                    }
                }
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
                cacheDb.close()
                stopKoin()
                Dispatchers.resetMain()
                main.close()
            }
        }

    @Test
    fun rememberDetailPagingStateFromFactoriesClearsStaleItemsOnThrowingFactoryAndRecovers() =
        runBlocking {
            val main = Executors.newSingleThreadExecutor { Thread(it, "detail-paging-stale-error-test") }.asCoroutineDispatcher()
            Dispatchers.setMain(main)
            val scope = CoroutineScope(main + SupervisorJob())
            val cacheDb =
                Room
                    .memoryDatabaseBuilder<CacheDatabase>()
                    .setDriver(createDatabaseDriver())
                    .setQueryCoroutineContext(Dispatchers.IO)
                    .build()
            startKoin {
                modules(
                    module {
                        testSingle { cacheDb }
                        testSingle<PlatformFormatter> { TestFormatter() }
                    },
                )
            }
            try {
                withContext(main) {
                    withTimeout(10_000) {
                        val initialPost = createSamplePost(id = "initial", text = "initial")
                        val recoveredPost = createSamplePost(id = "recovered", text = "recovered")
                        val factoryFlow =
                            MutableStateFlow<() -> RemoteLoader<UiTimelineV2>> {
                                object : RemoteLoader<UiTimelineV2> {
                                    override suspend fun load(
                                        pageSize: Int,
                                        request: PagingRequest,
                                    ): PagingResult<UiTimelineV2> =
                                        PagingResult(
                                            data = listOf(initialPost),
                                            endOfPaginationReached = true,
                                        )
                                }
                            }
                        val states = MutableStateFlow<PagingState<UiTimelineV2>?>(null)

                        scope.launch {
                            moleculeFlow(RecompositionMode.Immediate) {
                                rememberDetailPagingStateFromFactories(loaderFactoryFlow = factoryFlow)
                            }.collect { state ->
                                states.value = state
                            }
                        }

                        val loaded =
                            states
                                .filterNotNull()
                                .first { state ->
                                    state is PagingState.Success && state.itemCount == 1
                                } as PagingState.Success
                        assertEquals(initialPost.statusKey, loaded.peek(0)?.statusKey)

                        factoryFlow.value = {
                            throw IllegalStateException("capability unavailable")
                        }
                        states.filterNotNull().first { it is PagingState.Error }

                        factoryFlow.value = {
                            object : RemoteLoader<UiTimelineV2> {
                                override suspend fun load(
                                    pageSize: Int,
                                    request: PagingRequest,
                                ): PagingResult<UiTimelineV2> =
                                    PagingResult(
                                        data = listOf(recoveredPost),
                                        endOfPaginationReached = true,
                                    )
                            }
                        }
                        val recovered =
                            states
                                .filterNotNull()
                                .first { state ->
                                    state is PagingState.Success &&
                                        state.itemCount == 1 &&
                                        state.peek(0)?.statusKey == recoveredPost.statusKey
                                } as PagingState.Success
                        assertEquals(recoveredPost.statusKey, recovered.peek(0)?.statusKey)
                    }
                }
            } finally {
                scope.coroutineContext.job.cancelAndJoin()
                cacheDb.close()
                stopKoin()
                Dispatchers.resetMain()
                main.close()
            }
        }

    private fun card(id: String): UiPluginWidgetCard =
        UiPluginWidgetCard(
            pluginId = "org.example.plugin",
            pluginName = "Example",
            pluginIconPath = null,
            id = id,
            title = id,
            body = persistentListOf(UiWidgetNode.Text(id)),
        )
}

private class CountingProcessorService : TimelineProcessorService {
    private val processing = MutableStateFlow(0L)
    override val processingRevision: StateFlow<Long> = processing.asStateFlow()
    private val overlay = MutableStateFlow(0L)
    override val overlayRevision: StateFlow<Long> = overlay.asStateFlow()
    private val cardsByEntityKey = MutableStateFlow<Map<String, ImmutableList<UiPluginWidgetCard>>>(emptyMap())
    private val lookupCounts = mutableMapOf<MicroBlogKey, AtomicInteger>()
    val submittedKeys = CopyOnWriteArrayList<MicroBlogKey>()

    override fun submitPosts(posts: List<UiTimelineV2.Post>) {
        posts.forEach { submittedKeys.add(it.statusKey) }
    }

    override fun widgetsForPost(post: UiTimelineV2.Post): ImmutableList<UiPluginWidgetCard> {
        lookupCounts.getOrPut(post.statusKey) { AtomicInteger(0) }.incrementAndGet()
        return cardsByEntityKey.value[post.pluginPostEntityKey()] ?: persistentListOf()
    }

    fun widgetLookupsFor(key: MicroBlogKey): Int = lookupCounts[key]?.get() ?: 0

    fun emitCards(
        post: UiTimelineV2.Post,
        cards: List<UiPluginWidgetCard>,
    ) {
        cardsByEntityKey.update { current ->
            current + (post.pluginPostEntityKey() to cards.toImmutableList())
        }
        overlay.update { it + 1L }
    }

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
}
