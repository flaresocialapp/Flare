package dev.dimension.flare.data.datasource.microblog.paging

import androidx.paging.ExperimentalPagingApi
import androidx.paging.LoadType
import androidx.paging.RemoteMediator
import dev.dimension.flare.data.database.app.AppDatabase
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.cache.model.DbPagingTimelineWithStatus
import dev.dimension.flare.data.model.tab.MixedTimelineLoaderFactory
import dev.dimension.flare.data.model.tab.TimelineResolver
import dev.dimension.flare.data.model.tab.UiGroupTimelineTabItem
import dev.dimension.flare.data.model.tab.UiTimelineTabItem
import dev.dimension.flare.data.model.tab.isSystemHomeMixedTimeline
import dev.dimension.flare.data.repository.SettingsRepository
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.model.PlatformRegistry
import dev.dimension.flare.ui.model.UiTimelineV2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapLatest
import org.koin.core.annotation.Provided
import org.koin.core.annotation.Single

internal data class SharedHomeMatch(
    val tabId: String,
    val accountKeys: Set<MicroBlogKey>,
    val refreshSession: HomeTimelineRefreshSessions.Session,
)

@Single
internal class SharedHomeCacheResolver(
    private val settingsRepository: SettingsRepository,
    private val appDatabase: AppDatabase,
    @Provided private val platformRegistry: PlatformRegistry,
    private val timelineResolver: TimelineResolver,
    private val refreshSessions: HomeTimelineRefreshSessions,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun resolve(pagingKey: String): SharedHomeMatch? {
        if (!settingsRepository.appSettings.first().rememberHomeTimelinePosition) return null
        // Resolve shared-cache ownership only on a remote write; ordinary cache reads never wait for it.
        return settingsRepository.homeTimelineTabs
            .combine(appDatabase.accountDao().allAccounts()) { tabs, accounts ->
                tabs to accounts.filter { platformRegistry.get(it.platformId) != null }.map { it.account_key }.toSet()
            }.mapLatest { (tabs, accounts) ->
                for (tab in tabs) {
                    try {
                        val accountKeys = timelineResolver.accountKeys(tab)
                        if (!accounts.containsAll(accountKeys)) continue
                        val source = resolveLoader(tab, tabs).first()
                        if (source is CacheableRemoteLoader<*> && source.pagingKey == pagingKey) {
                            return@mapLatest SharedHomeMatch(
                                tabId = tab.id,
                                accountKeys = accountKeys,
                                refreshSession = refreshSessions.forTimeline(tab.id, pagingKey),
                            )
                        }
                    } catch (exception: Exception) {
                        if (exception is CancellationException) throw exception
                        // A broken Home configuration must not block unrelated timelines.
                    }
                }
                null
            }.first()
    }

    private fun resolveLoader(
        tab: UiTimelineTabItem,
        allTabs: List<UiTimelineTabItem>,
    ): Flow<RemoteLoader<UiTimelineV2>> =
        if (tab.isSystemHomeMixedTimeline && tab is UiGroupTimelineTabItem) {
            val enabledTabs =
                allTabs
                    .filterNot { it.isSystemHomeMixedTimeline }
                    .filter { it.enabled }
                    .sortedBy { it.id }
            if (enabledTabs.isEmpty()) {
                flowOf(notSupported())
            } else {
                combine(enabledTabs.map { timelineResolver.resolveLoader(it) }) { loaders ->
                    MixedTimelineLoaderFactory.create(loaders.toList(), tab.mergePolicy)
                }
            }
        } else {
            timelineResolver.resolveLoader(tab)
        }
}

@OptIn(ExperimentalPagingApi::class)
internal class SharedHomeSyncDelegate(
    private val loader: CacheableRemoteLoader<UiTimelineV2>,
    private val database: CacheDatabase,
    private val notifyError: (Throwable) -> Unit = {},
    private val refreshOnInitialize: suspend () -> Boolean = { true },
    private val forceInitialRefresh: Boolean = false,
    private val beforeCommitInTransaction: () -> Unit = {},
    private val ingestPipeline: TimelineIngestPipeline = TimelineIngestPipeline.Default,
    private val onBatchPersisted: (List<DbPagingTimelineWithStatus>) -> Unit = {},
    private val sharedHomeResolverProvider: (() -> SharedHomeCacheResolver?)? = null,
    private val retainedHome: (suspend () -> TimelineRemoteMediator?)? = null,
) : TimelineSyncStrategy {
    override val pagingKey: String
        get() = loader.pagingKey

    private var suppressInitialPrepend = false
    private var refreshSharedHomeOnPrepend = false

    private val standardStrategy =
        StandardTimelineSyncStrategy(
            loader = loader,
            database = database,
            notifyError = notifyError,
            refreshOnInitialize = refreshOnInitialize,
            forceInitialRefresh = forceInitialRefresh,
            ingestPipeline = ingestPipeline,
            onBatchPersisted = onBatchPersisted,
        )

    override suspend fun initialize(): RemoteMediator.InitializeAction {
        if (forceInitialRefresh || !database.pagingTimelineDao().anyPaging(pagingKey)) {
            return RemoteMediator.InitializeAction.LAUNCH_INITIAL_REFRESH
        }
        val shouldRefresh = refreshOnInitialize()
        suppressInitialPrepend = loader.supportPrepend && !shouldRefresh
        refreshSharedHomeOnPrepend = loader.supportPrepend && shouldRefresh
        return if (!shouldRefresh || loader.supportPrepend) {
            RemoteMediator.InitializeAction.SKIP_INITIAL_REFRESH
        } else {
            RemoteMediator.InitializeAction.LAUNCH_INITIAL_REFRESH
        }
    }

    override suspend fun load(
        loadType: LoadType,
        pageSize: Int,
    ): RemoteMediator.MediatorResult {
        if (loadType == LoadType.PREPEND && suppressInitialPrepend) {
            suppressInitialPrepend = false
            return RemoteMediator.MediatorResult.Success(endOfPaginationReached = true)
        }
        if (loadType == LoadType.REFRESH) {
            suppressInitialPrepend = false
            refreshSharedHomeOnPrepend = false
        }
        val home = resolveHomeStrategy()
        return if (home != null && loadType == LoadType.PREPEND && refreshSharedHomeOnPrepend) {
            // Ordinary prepend sources use this boundary for their initial head refresh.
            when (val result = home.load(LoadType.REFRESH, pageSize)) {
                is RemoteMediator.MediatorResult.Error -> {
                    result
                }

                is RemoteMediator.MediatorResult.Success -> {
                    refreshSharedHomeOnPrepend = false
                    RemoteMediator.MediatorResult.Success(endOfPaginationReached = true)
                }
            }
        } else {
            (home?.load(loadType, pageSize) ?: standardStrategy.load(loadType, pageSize)).also {
                if (loadType == LoadType.PREPEND && it is RemoteMediator.MediatorResult.Success) {
                    refreshSharedHomeOnPrepend = false
                }
            }
        }
    }

    private suspend fun resolveHomeStrategy(): TimelineSyncStrategy? {
        retainedHome?.invoke()?.let { return it.syncStrategy }
        val resolver = sharedHomeResolverProvider?.invoke() ?: return null
        val match = resolver.resolve(loader.pagingKey) ?: return null
        return HomeTimelineSyncStrategy(
            loader = loader,
            database = database,
            retainHistory = true,
            notifyError = notifyError,
            accountKeys = match.accountKeys,
            refreshSession = match.refreshSession,
            beforeCommitInTransaction = beforeCommitInTransaction,
            ingestPipeline = ingestPipeline,
            onBatchPersisted = onBatchPersisted,
        )
    }
}
