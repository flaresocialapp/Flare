package dev.dimension.flare.ui.presenter.pipeline

import dev.dimension.flare.common.TestFormatter
import dev.dimension.flare.data.database.cache.model.DbPagingTimeline
import dev.dimension.flare.data.database.cache.model.DbPagingTimelineWithStatus
import dev.dimension.flare.data.database.cache.model.DbStatus
import dev.dimension.flare.data.database.cache.model.DbStatusReference
import dev.dimension.flare.data.database.cache.model.DbStatusReferenceWithStatus
import dev.dimension.flare.data.database.cache.model.DbStatusWithReference
import dev.dimension.flare.data.database.cache.model.DbStatusWithUser
import dev.dimension.flare.data.database.cache.model.DbTimelineItemPresentationReference
import dev.dimension.flare.data.database.cache.model.DbTimelineItemPresentationReferenceWithStatus
import dev.dimension.flare.data.database.cache.model.DbTimelineItemPresentationType
import dev.dimension.flare.data.database.cache.model.DbUser
import dev.dimension.flare.data.database.cache.model.TranslationDisplayMode
import dev.dimension.flare.data.datasource.microblog.paging.ItemAccessObserver
import dev.dimension.flare.data.plugin.TimelineProcessorService
import dev.dimension.flare.data.translation.PreTranslationService
import dev.dimension.flare.di.startKoin
import dev.dimension.flare.di.testSingle
import dev.dimension.flare.model.AccountType
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.model.ReferenceType
import dev.dimension.flare.ui.humanizer.PlatformFormatter
import dev.dimension.flare.ui.model.UiPluginWidgetCard
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.createSamplePost
import dev.dimension.flare.ui.render.toUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class TimelineEnricherTest {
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
    fun pluginWidgetEnricherSubmitsNewVisiblePostsOnceAndSkipsDuplicatesWithinSameRevision() {
        val service = FakeTimelineProcessorService()
        val enricher = PluginWidgetEnricher(service)
        val posts = List(1_025) { index -> createSamplePost(id = "row-$index") }

        enricher.onVisibleItems(sourceGeneration = 1L, revision = 0L, items = posts)
        assertEquals(posts.map { it.statusKey }, service.submittedKeys)
        assertEquals(1, service.submitCalls)

        service.resetSubmissions()
        enricher.onVisibleItems(sourceGeneration = 1L, revision = 0L, items = posts)
        assertTrue(service.submittedKeys.isEmpty())
        assertEquals(0, service.submitCalls)

        val extraPost = createSamplePost(id = "row-1025")
        val withExtra = posts + extraPost
        enricher.onVisibleItems(sourceGeneration = 1L, revision = 0L, items = withExtra)
        assertEquals(listOf(extraPost.statusKey), service.submittedKeys)
        assertEquals(1, service.submitCalls)

        service.resetSubmissions()
        enricher.onVisibleItems(sourceGeneration = 1L, revision = 1L, items = withExtra)
        assertEquals(withExtra.map { it.statusKey }, service.submittedKeys)
        assertEquals(1, service.submitCalls)

        service.resetSubmissions()
        enricher.onSourceReset()
        enricher.onVisibleItems(sourceGeneration = 1L, revision = 1L, items = listOf(extraPost))
        assertEquals(listOf(extraPost.statusKey), service.submittedKeys)
    }

    @Test
    fun pluginWidgetEnricherCollectsDisplayPostAndInlineParentsAndSkipsGaps() {
        val service = FakeTimelineProcessorService()
        val enricher = PluginWidgetEnricher(service)
        val original = createSamplePost(id = "orig-1")
        val quoted = createSamplePost(id = "quoted-1")
        val parentPost = createSamplePost(id = "parent-1")
        val replyPost = createSamplePost(id = "reply-1")
        val gap =
            UiTimelineV2.Gap(
                statusKey = MicroBlogKey("gap-1", "sampleHost"),
                createdAt = Instant.fromEpochSeconds(1_700_000_000L).toUi(),
                nextKey = "cursor-2",
            )
        val repostItem =
            UiTimelineV2.TimelinePostItem(
                post = createSamplePost(id = "repost-wrapper"),
                presentation =
                    UiTimelineV2.PostPresentation(
                        repost = original,
                        quotes = persistentListOf(quoted),
                    ),
            )
        val replyItem =
            UiTimelineV2.TimelinePostItem(
                post = replyPost,
                presentation =
                    UiTimelineV2.PostPresentation(
                        inlineParents = persistentListOf(UiTimelineV2.TimelinePostItem(post = parentPost)),
                    ),
            )

        enricher.onVisibleItems(
            sourceGeneration = 1L,
            revision = 0L,
            items = listOf(gap, repostItem, replyItem, original),
        )
        assertEquals(
            listOf(original.statusKey, replyPost.statusKey, parentPost.statusKey),
            service.submittedKeys,
        )

        val nullEnricher = PluginWidgetEnricher(null)
        nullEnricher.onVisibleItems(sourceGeneration = 1L, revision = 0L, items = listOf(repostItem))
        nullEnricher.onItemAccessed(repostItem)
        nullEnricher.onRefreshRequested()
        nullEnricher.onSourceReset()
    }

    @Test
    fun pluginWidgetEnricherResubmitsOnItemAccessedAndClearsCooldownOnRefresh() {
        val service = FakeTimelineProcessorService()
        val enricher = PluginWidgetEnricher(service)
        val post = createSamplePost(id = "post-1")
        val parent = createSamplePost(id = "parent-1")
        val reply =
            UiTimelineV2.TimelinePostItem(
                post = post,
                presentation =
                    UiTimelineV2.PostPresentation(
                        inlineParents = persistentListOf(UiTimelineV2.TimelinePostItem(post = parent)),
                    ),
            )

        enricher.onVisibleItems(sourceGeneration = 1L, revision = 0L, items = listOf(reply))
        service.resetSubmissions()

        enricher.onItemAccessed(reply)
        assertEquals(listOf(post.statusKey, parent.statusKey), service.submittedKeys)

        enricher.onRefreshRequested()
        assertEquals(1, service.clearFailureCooldownCalls)
    }

    @Test
    fun itemAccessObserverEnricherPromotesPendingOnRefreshPresentedAndStopsImmediatelyOnClear() {
        val enricher = ItemAccessObserverEnricher()
        val post1 = createSamplePost(id = "post-1")
        val post2 = createSamplePost(id = "post-2")
        val post3 = createSamplePost(id = "post-3")
        val obs1 = RecordingItemAccessObserver()
        val obs2 = RecordingItemAccessObserver()

        enricher.setPendingObserver(obs1)
        enricher.onItemAccessed(post1)
        assertTrue(obs1.accessed.isEmpty())

        enricher.onRefreshPresented()
        enricher.onItemAccessed(post1)
        assertEquals(listOf(post1.statusKey), obs1.accessed)

        enricher.setPendingObserver(obs2)
        enricher.onItemAccessed(post2)
        assertEquals(listOf(post1.statusKey, post2.statusKey), obs1.accessed)
        assertTrue(obs2.accessed.isEmpty())

        enricher.clearObserver(obs1)
        enricher.onItemAccessed(post2)
        assertEquals(listOf(post1.statusKey, post2.statusKey), obs1.accessed)
        assertTrue(obs2.accessed.isEmpty())

        enricher.onRefreshPresented()
        enricher.onItemAccessed(post3)
        assertEquals(listOf(post3.statusKey), obs2.accessed)

        enricher.clearObserver(obs1)
        enricher.onItemAccessed(post1)
        assertEquals(listOf(post3.statusKey, post1.statusKey), obs2.accessed)

        enricher.clearObserver(obs2)
        enricher.onItemAccessed(post2)
        assertEquals(listOf(post3.statusKey, post1.statusKey), obs2.accessed)

        enricher.setPendingObserver(obs1)
        enricher.onRefreshPresented()
        enricher.setPendingObserver(obs2)
        enricher.onSourceReset()
        enricher.onItemAccessed(post1)
        assertEquals(listOf(post1.statusKey, post2.statusKey, post1.statusKey), obs1.accessed)
        assertEquals(listOf(post3.statusKey, post1.statusKey), obs2.accessed)

        enricher.onRefreshPresented()
        enricher.onItemAccessed(post2)
        assertEquals(listOf(post3.statusKey, post1.statusKey, post2.statusKey), obs2.accessed)

        enricher.clearObserver(obs2)
        enricher.onItemAccessed(post3)
        assertEquals(listOf(post3.statusKey, post1.statusKey, post2.statusKey), obs2.accessed)
    }

    @Test
    fun itemAccessObserverEnricherNeverLeaksClearedObserverWhenRacingWithRefreshPresented() =
        runTest {
            val post = createSamplePost(id = "race-post")
            withContext(Dispatchers.Default) {
                repeat(2_000) {
                    val enricher = ItemAccessObserverEnricher()
                    val observer = RecordingItemAccessObserver()
                    enricher.setPendingObserver(observer)
                    coroutineScope {
                        launch { enricher.onRefreshPresented() }
                        launch { enricher.clearObserver(observer) }
                    }
                    enricher.onItemAccessed(post)
                    enricher.onRefreshPresented()
                    enricher.onItemAccessed(post)
                    assertTrue(observer.accessed.isEmpty())
                }
            }
        }

    @Test
    fun preTranslationEnricherEnqueuesDistinctStatusesAfterCommit() {
        val service = RecordingPreTranslationService()
        val enricher = PreTranslationEnricher(service)
        val accountType = AccountType.Specific(MicroBlogKey("user", "sampleHost"))
        val rootPost = createSamplePost(id = "root").copy(accountType = accountType)
        val refPost = createSamplePost(id = "ref").copy(accountType = accountType)
        val quotePost = createSamplePost(id = "quote").copy(accountType = accountType)
        val rootStatus = DbStatus(rootPost.statusKey, accountType, rootPost, 0)
        val refStatus = DbStatus(refPost.statusKey, accountType, refPost, 0)
        val quoteStatus = DbStatus(quotePost.statusKey, accountType, quotePost, 0)
        val timeline =
            DbPagingTimeline(
                pagingKey = "home",
                statusId = rootStatus.id,
                sortId = 1L,
            )
        val row =
            DbPagingTimelineWithStatus(
                timeline = timeline,
                status =
                    DbStatusWithReference(
                        status = DbStatusWithUser(data = rootStatus),
                        references =
                            listOf(
                                DbStatusReferenceWithStatus(
                                    reference =
                                        DbStatusReference(
                                            referenceType = ReferenceType.Reply,
                                            statusId = rootStatus.id,
                                            referenceStatusId = refStatus.id,
                                        ),
                                    status = DbStatusWithUser(data = refStatus),
                                ),
                            ),
                    ),
                presentationReferences =
                    listOf(
                        DbTimelineItemPresentationReferenceWithStatus(
                            reference =
                                DbTimelineItemPresentationReference(
                                    pagingKey = timeline.pagingKey,
                                    timelineId = timeline._id,
                                    referenceStatusId = quoteStatus.id,
                                    presentationType = DbTimelineItemPresentationType.Quote,
                                ),
                            status =
                                DbStatusWithReference(
                                    status = DbStatusWithUser(data = quoteStatus),
                                    references =
                                        listOf(
                                            DbStatusReferenceWithStatus(
                                                reference =
                                                    DbStatusReference(
                                                        referenceType = ReferenceType.Reply,
                                                        statusId = quoteStatus.id,
                                                        referenceStatusId = refStatus.id,
                                                    ),
                                                status = DbStatusWithUser(data = refStatus),
                                            ),
                                        ),
                                ),
                        ),
                    ),
            )

        enricher.onBatchPersisted(emptyList(), allowLongText = true)
        assertTrue(service.calls.isEmpty())

        enricher.onBatchPersisted(listOf(row, row), allowLongText = true)
        assertEquals(1, service.calls.size)
        val (enqueued, allowLongText) = service.calls.single()
        assertEquals(listOf(rootStatus.id, refStatus.id, quoteStatus.id), enqueued.map { it.id })
        assertTrue(allowLongText)
    }

    @Test
    fun timelineEnricherHubCombinesEmptyAndStateFlowRevisionsAndFansOutLifecycleEvents() =
        runTest {
            val translationService = RecordingPreTranslationService()
            val pluginService = FakeTimelineProcessorService()
            val resettingFlow = MutableStateFlow(3L)
            val resettingEnricher = RecordingEnricher(resettingFlow)
            val observerEnricher = ItemAccessObserverEnricher()
            val hub =
                TimelineEnricherHub(
                    listOf(
                        PreTranslationEnricher(translationService),
                        PluginWidgetEnricher(pluginService),
                        observerEnricher,
                        resettingEnricher,
                    ),
                )

            val revisions = mutableListOf<Long>()
            val collector =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    hub.submissionRevision.toList(revisions)
                }

            assertEquals(listOf(0L), revisions)

            pluginService.bumpProcessingRevision()
            assertEquals(listOf(0L, 1L), revisions)

            pluginService.bumpProcessingRevision()
            assertEquals(listOf(0L, 1L, 2L), revisions)

            pluginService.bumpOverlayRevision()
            assertEquals(listOf(0L, 1L, 2L), revisions)

            resettingFlow.value = 0L
            assertEquals(listOf(0L, 1L, 2L, 3L), revisions)

            collector.cancel()

            val accountType = AccountType.Specific(MicroBlogKey("user", "sampleHost"))
            val post = createSamplePost(id = "hub-post").copy(accountType = accountType)
            val observer = RecordingItemAccessObserver()
            observerEnricher.setPendingObserver(observer)
            observerEnricher.onRefreshPresented()

            val row =
                DbPagingTimelineWithStatus(
                    timeline = DbPagingTimeline(pagingKey = "home", statusId = "s1", sortId = 1L),
                    status =
                        DbStatusWithReference(
                            status = DbStatusWithUser(data = DbStatus(post.statusKey, accountType, post, 0)),
                            references = emptyList(),
                        ),
                )

            hub.onBatchPersisted(listOf(row), allowLongText = true)
            hub.onVisibleItems(sourceGeneration = 2L, revision = 1L, items = listOf(post))
            hub.onItemAccessed(post)
            hub.onRefreshRequested()
            hub.onSourceReset()

            assertEquals(1, translationService.calls.size)
            assertEquals(listOf(post.statusKey, post.statusKey), pluginService.submittedKeys)
            assertEquals(1, pluginService.clearFailureCooldownCalls)
            assertEquals(listOf(post.statusKey), observer.accessed)
            assertEquals(
                listOf("batch:true", "visible:2:1:1", "access:1", "refresh", "reset"),
                resettingEnricher.events,
            )

            val emptyRevisions = TimelineEnricherHub(emptyList()).submissionRevision.toList()
            assertEquals(listOf(0L), emptyRevisions)
        }
}

private class FakeTimelineProcessorService : TimelineProcessorService {
    private val processing = MutableStateFlow(0L)
    override val processingRevision: StateFlow<Long> = processing.asStateFlow()
    private val overlay = MutableStateFlow(0L)
    override val overlayRevision: StateFlow<Long> = overlay.asStateFlow()

    val submittedKeys = mutableListOf<MicroBlogKey>()
    var submitCalls = 0
    var clearFailureCooldownCalls = 0

    override fun submitPosts(posts: List<UiTimelineV2.Post>) {
        submitCalls += 1
        posts.forEach { submittedKeys.add(it.statusKey) }
    }

    override fun widgetsForPost(post: UiTimelineV2.Post): ImmutableList<UiPluginWidgetCard> = persistentListOf()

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

    override fun clearFailureCooldowns() {
        clearFailureCooldownCalls += 1
    }

    fun resetSubmissions() {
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

private class RecordingItemAccessObserver : ItemAccessObserver {
    val accessed = mutableListOf<MicroBlogKey>()

    override fun onItemAccessed(item: UiTimelineV2) {
        accessed.add(item.statusKey)
    }
}

private class RecordingPreTranslationService : PreTranslationService {
    val calls = mutableListOf<Pair<List<DbStatus>, Boolean>>()

    override fun enqueueStatuses(
        statuses: List<DbStatus>,
        allowLongText: Boolean,
    ) {
        calls.add(statuses to allowLongText)
    }

    override fun enqueueProfile(user: DbUser) = Unit

    override fun retryStatus(
        accountType: AccountType,
        statusKey: MicroBlogKey,
    ) = Unit

    override fun setStatusDisplayMode(
        accountType: AccountType,
        statusKey: MicroBlogKey,
        mode: TranslationDisplayMode,
    ) = Unit

    override fun retryProfile(userKey: MicroBlogKey) = Unit

    override fun setProfileDisplayMode(
        userKey: MicroBlogKey,
        mode: TranslationDisplayMode,
    ) = Unit
}

private class RecordingEnricher(
    override val submissionRevision: Flow<Long>,
) : TimelineEnricher {
    val events = mutableListOf<String>()

    override fun onBatchPersisted(
        items: List<DbPagingTimelineWithStatus>,
        allowLongText: Boolean,
    ) {
        events.add("batch:$allowLongText")
    }

    override fun onVisibleItems(
        sourceGeneration: Long,
        revision: Long,
        items: List<UiTimelineV2>,
    ) {
        events.add("visible:$sourceGeneration:$revision:${items.size}")
    }

    override fun onItemAccessed(item: UiTimelineV2) {
        events.add("access:1")
    }

    override fun onRefreshRequested() {
        events.add("refresh")
    }

    override fun onSourceReset() {
        events.add("reset")
    }
}
