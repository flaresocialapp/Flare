package dev.dimension.flare.data.datasource.microblog.paging

import androidx.room3.Room
import dev.dimension.flare.createTestFileSystem
import dev.dimension.flare.createTestRootPath
import dev.dimension.flare.data.database.app.AppDatabase
import dev.dimension.flare.data.database.app.model.DbAccount
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.createDatabaseDriver
import dev.dimension.flare.data.datastore.AppDataStore
import dev.dimension.flare.data.io.OkioFileStorage
import dev.dimension.flare.data.model.tab.GroupSource
import dev.dimension.flare.data.model.tab.SYSTEM_HOME_MIXED_TIMELINE_ID
import dev.dimension.flare.data.model.tab.TabSettingsV2
import dev.dimension.flare.data.model.tab.TimelineLoaderFactory
import dev.dimension.flare.data.model.tab.TimelineMergePolicy
import dev.dimension.flare.data.model.tab.TimelinePresentation
import dev.dimension.flare.data.model.tab.TimelineResolver
import dev.dimension.flare.data.model.tab.TimelineSlot
import dev.dimension.flare.data.model.tab.TimelineSlotContent
import dev.dimension.flare.data.model.tab.TimelineSpec
import dev.dimension.flare.data.model.tab.remoteLoaderFactory
import dev.dimension.flare.data.model.tab.toSlot
import dev.dimension.flare.data.repository.SettingsRepository
import dev.dimension.flare.deleteTestRootPath
import dev.dimension.flare.di.startKoin
import dev.dimension.flare.di.testSingle
import dev.dimension.flare.memoryDatabaseBuilder
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.model.PlatformRuntimeData
import dev.dimension.flare.testPlatformRegistry
import dev.dimension.flare.ui.model.UiIcon
import dev.dimension.flare.ui.model.UiStrings
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.asType
import dev.dimension.flare.unavailableAccountService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class SharedHomeCacheResolverTest {
    @Test
    fun returnsNullWhenRememberHomeTimelinePositionIsDisabled() =
        withHarness(rememberHomePosition = false) { harness ->
            val account = MicroBlogKey("home", "example.invalid")
            harness.app.accountDao().insert(DbAccount(account, "{}", "xQt", 0))
            val slot = harness.sourceSlot(account)
            harness.settings.updateTabSettingsV2 { TabSettingsV2(homeSlots = listOf(slot)) }

            assertNull(harness.resolver.resolve("home_key"))
        }

    @Test
    fun matchesActiveHomeTabWithoutInstantiatingTimelinePresenters() =
        withHarness(rememberHomePosition = true) { harness ->
            val account = MicroBlogKey("home", "example.invalid")
            harness.app.accountDao().insert(DbAccount(account, "{}", "xQt", 0))
            val slot = harness.sourceSlot(account)
            harness.settings.updateTabSettingsV2 { TabSettingsV2(homeSlots = listOf(slot)) }

            val match = harness.resolver.resolve("home_key")

            assertNotNull(match)
            assertEquals(slot.id, match.tabId)
            assertEquals(setOf(account), match.accountKeys)
            assertSame(harness.sessions.forTimeline(slot.id, "home_key"), match.refreshSession)
        }

    @Test
    fun matchesSystemHomeMixedTimelineUsingEnabledNonSystemTabs() =
        withHarness(rememberHomePosition = true) { harness ->
            val firstAccount = MicroBlogKey("first", "example.invalid")
            val secondAccount = MicroBlogKey("second", "example.invalid")
            harness.app.accountDao().insert(DbAccount(firstAccount, "{}", "xQt", 0))
            harness.app.accountDao().insert(DbAccount(secondAccount, "{}", "xQt", 0))
            val firstSlot = harness.sourceSlot(firstAccount, pagingKey = "first_key")
            val secondSlot = harness.sourceSlot(secondAccount, pagingKey = "second_key")
            val systemMixedSlot =
                TimelineSlot(
                    id = SYSTEM_HOME_MIXED_TIMELINE_ID,
                    content =
                        TimelineSlotContent.Group(
                            children = listOf(firstSlot, secondSlot),
                            source = GroupSource.SystemHome,
                            mergePolicy = TimelineMergePolicy.Time,
                        ),
                    presentation = TimelinePresentation(enabled = true),
                )
            harness.settings.updateTabSettingsV2 {
                TabSettingsV2(homeSlots = listOf(systemMixedSlot, firstSlot, secondSlot))
            }
            val expectedMixedKey =
                dev.dimension.flare.data.datasource.microblog
                    .MixedRemoteMediator(
                        database = harness.cache,
                        mediators = listOf(harness.leaf("first_key"), harness.leaf("second_key")),
                        mergePolicy = TimelineMergePolicy.Time,
                    ).pagingKey

            val match = harness.resolver.resolve(expectedMixedKey)

            assertNotNull(match)
            assertEquals(SYSTEM_HOME_MIXED_TIMELINE_ID, match.tabId)
            assertEquals(setOf(firstAccount, secondAccount), match.accountKeys)
            assertSame(harness.sessions.forTimeline(SYSTEM_HOME_MIXED_TIMELINE_ID, expectedMixedKey), match.refreshSession)
        }

    @Test
    fun skipsBrokenAndMissingAccountTabsAndCancelsWhenAccountIsDeleted() =
        withHarness(rememberHomePosition = true) { harness ->
            val activeAccount = MicroBlogKey("active", "example.invalid")
            val missingAccount = MicroBlogKey("missing", "example.invalid")
            harness.app.accountDao().insert(DbAccount(activeAccount, "{}", "xQt", 0))
            harness.app.accountDao().insert(DbAccount(missingAccount, "{}", "xQt", 0))

            val brokenSlot = harness.brokenSlot(activeAccount)
            val missingSlot = harness.suspendingSlot(missingAccount)
            val activeSlot = harness.sourceSlot(activeAccount, pagingKey = "shared_key")
            harness.settings.updateTabSettingsV2 {
                TabSettingsV2(homeSlots = listOf(brokenSlot, missingSlot, activeSlot))
            }

            val pending = async { harness.resolver.resolve("shared_key") }
            withTimeout(10_000) { harness.suspendingStarted.await() }
            harness.app.accountDao().delete(missingAccount)

            val match = withTimeout(10_000) { pending.await() }
            assertNotNull(match)
            assertEquals(activeSlot.id, match.tabId)
            assertEquals(setOf(activeAccount), match.accountKeys)
            assertSame(harness.sessions.forTimeline(activeSlot.id, "shared_key"), match.refreshSession)
        }

    @Test
    fun returnsNullForUnrelatedPagingKey() =
        withHarness(rememberHomePosition = true) { harness ->
            val account = MicroBlogKey("home", "example.invalid")
            harness.app.accountDao().insert(DbAccount(account, "{}", "xQt", 0))
            val slot = harness.sourceSlot(account, pagingKey = "home_key")
            harness.settings.updateTabSettingsV2 { TabSettingsV2(homeSlots = listOf(slot)) }

            assertNull(harness.resolver.resolve("other_key"))
        }

    private class Harness(
        val cache: CacheDatabase,
        val app: AppDatabase,
        val settings: SettingsRepository,
        val sessions: HomeTimelineRefreshSessions,
        val resolver: SharedHomeCacheResolver,
        val suspendingStarted: CompletableDeferred<Unit>,
        private val sourceSpec: TimelineSpec<TimelineSpec.AccountResourceData>,
        private val brokenSpec: TimelineSpec<TimelineSpec.AccountBasedData>,
        private val suspendingSpec: TimelineSpec<TimelineSpec.AccountBasedData>,
    ) {
        fun leaf(pagingKey: String): CacheableRemoteLoader<UiTimelineV2> =
            object : CacheableRemoteLoader<UiTimelineV2> {
                override val pagingKey: String = pagingKey

                override suspend fun load(
                    pageSize: Int,
                    request: PagingRequest,
                ): PagingResult<UiTimelineV2> = PagingResult(emptyList())
            }

        fun sourceSlot(
            account: MicroBlogKey,
            pagingKey: String = "home_key",
        ): TimelineSlot = sourceSpec.source(TimelineSpec.AccountResourceData(account, pagingKey)).toSlot()

        fun brokenSlot(account: MicroBlogKey): TimelineSlot = brokenSpec.source(TimelineSpec.AccountBasedData(account)).toSlot()

        fun suspendingSlot(account: MicroBlogKey): TimelineSlot = suspendingSpec.source(TimelineSpec.AccountBasedData(account)).toSlot()
    }

    private fun withHarness(
        rememberHomePosition: Boolean,
        block: suspend kotlinx.coroutines.CoroutineScope.(Harness) -> Unit,
    ) = runBlocking {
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
            val suspendingStarted = CompletableDeferred<Unit>()
            val sourceSpec =
                TimelineSpec(
                    id = "test-source",
                    title = UiStrings.Home,
                    icon = UiIcon.Home.asType(),
                    serializer = TimelineSpec.AccountResourceData.serializer(),
                    targetId = { "${it.accountKey.id}:${it.resourceId}" },
                    loaderFactory =
                        remoteLoaderFactory { data ->
                            object : CacheableRemoteLoader<UiTimelineV2> {
                                override val pagingKey: String = data.resourceId

                                override suspend fun load(
                                    pageSize: Int,
                                    request: PagingRequest,
                                ): PagingResult<UiTimelineV2> = PagingResult(emptyList())
                            }
                        },
                )
            val brokenSpec =
                TimelineSpec(
                    id = "test-broken",
                    title = UiStrings.Home,
                    icon = UiIcon.Home.asType(),
                    serializer = TimelineSpec.AccountBasedData.serializer(),
                    targetId = { it.accountKey.id },
                    loaderFactory = remoteLoaderFactory { error("Broken loader configuration") },
                )
            val suspendingSpec =
                TimelineSpec(
                    id = "test-suspending",
                    title = UiStrings.Home,
                    icon = UiIcon.Home.asType(),
                    serializer = TimelineSpec.AccountBasedData.serializer(),
                    targetId = { it.accountKey.id },
                    loaderFactory =
                        TimelineLoaderFactory { _, _ ->
                            flow {
                                suspendingStarted.complete(Unit)
                                awaitCancellation()
                            }
                        },
                )
            val timelineResolver =
                TimelineResolver(
                    PlatformRuntimeData(platformSpecs = emptyList(), extraTimelineSpecs = listOf(sourceSpec, brokenSpec, suspendingSpec)),
                    unavailableAccountService(),
                )
            val appData = AppDataStore(storage)
            appData.appSettingsStore.updateData { it.copy(rememberHomeTimelinePosition = rememberHomePosition, mxgaEnabled = false) }
            val settings = SettingsRepository(storage, appData, timelineResolver, cache)
            val sessions = HomeTimelineRefreshSessions()
            val platformRegistry = testPlatformRegistry()
            startKoin {
                modules(
                    module {
                        testSingle { cache }
                        testSingle<CoroutineScope> { scope }
                    },
                )
            }
            val resolver =
                SharedHomeCacheResolver(
                    settingsRepository = settings,
                    appDatabase = app,
                    platformRegistry = platformRegistry,
                    timelineResolver = timelineResolver,
                    refreshSessions = sessions,
                )
            block(
                Harness(
                    cache = cache,
                    app = app,
                    settings = settings,
                    sessions = sessions,
                    resolver = resolver,
                    suspendingStarted = suspendingStarted,
                    sourceSpec = sourceSpec,
                    brokenSpec = brokenSpec,
                    suspendingSpec = suspendingSpec,
                ),
            )
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            stopKoin()
            cache.close()
            app.close()
            deleteTestRootPath(root)
        }
    }
}
