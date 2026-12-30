@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.dimension.flare.data.datasource.microblog.paging

import androidx.paging.ExperimentalPagingApi
import androidx.paging.LoadType
import androidx.paging.RemoteMediator
import androidx.room3.withReadTransaction
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.cache.connect
import dev.dimension.flare.data.database.cache.mapper.saveToDatabase
import dev.dimension.flare.data.database.cache.model.DbPagingKey
import dev.dimension.flare.data.database.cache.model.DbPagingTimeline
import dev.dimension.flare.data.database.cache.model.DbPagingTimelineWithStatus
import dev.dimension.flare.data.database.cache.model.DbStatus
import dev.dimension.flare.model.AccountType
import dev.dimension.flare.model.DbAccountType
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.render.toUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Clock
import kotlin.uuid.Uuid

@OptIn(ExperimentalPagingApi::class)
internal class HomeTimelineSyncStrategy(
    private val loader: CacheableRemoteLoader<UiTimelineV2>,
    private val database: CacheDatabase,
    private val retainHistory: Boolean,
    private val notifyError: (Throwable) -> Unit = {},
    private val refreshOnInitialize: suspend () -> Boolean = { true },
    private val accountKeys: Set<MicroBlogKey> = emptySet(),
    private val refreshSession: HomeTimelineRefreshSessions.Session? = null,
    private val forceInitialRefresh: Boolean = false,
    private val beforeCommitInTransaction: () -> Unit = {},
    private val ingestPipeline: TimelineIngestPipeline = TimelineIngestPipeline.Default,
    private val onBatchPersisted: (List<DbPagingTimelineWithStatus>) -> Unit = {},
) : TimelineSyncStrategy,
    GapLoader {
    private val mixedSource: MixedSyncSource? = loader as? MixedSyncSource
    private val ordersByTime: Boolean = mixedSource?.ordersByTime == true
    private val cachedNextKey = AtomicReference<CachedNextKey?>(null)
    private val replaceWriter = ReplaceHomeCacheWriter(database, loader)
    private val retainedWriter = RetainedHistoryGapWriter(database, loader, mixedSource, ordersByTime)
    private var suppressInitialPrepend = false

    private data class CachedNextKey(
        val metadata: DbPagingKey,
        val nextKey: String?,
    )

    override val pagingKey: String
        get() = loader.pagingKey

    override suspend fun initialize(): RemoteMediator.InitializeAction {
        if (forceInitialRefresh || !database.pagingTimelineDao().anyPaging(pagingKey)) {
            return RemoteMediator.InitializeAction.LAUNCH_INITIAL_REFRESH
        }
        val shouldRefresh = refreshOnInitialize()
        suppressInitialPrepend = loader.supportPrepend && !shouldRefresh
        return if (!shouldRefresh || (loader.supportPrepend && !retainHistory)) {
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
        }
        return if (loadType == LoadType.REFRESH && refreshSession != null) {
            refreshSession.mutex.withLock { loadHomePage(loadType, pageSize) }
        } else {
            loadHomePage(loadType, pageSize)
        }
    }

    private suspend fun loadHomePage(
        loadType: LoadType,
        pageSize: Int,
    ): RemoteMediator.MediatorResult {
        val dao = database.pagingTimelineDao()
        currentCoroutineContext().ensureActive()
        val before =
            dao.getPagingKeyMetadata(pagingKey)
                ?: database.connect {
                    currentCoroutineContext().ensureActive()
                    dao.getPagingKeyMetadata(pagingKey) ?: DbPagingKey(pagingKey, accountKeys = Json.encodeToString(accountKeys))
                        .also { dao.insertPagingKey(it) }
                }
        if (loadType == LoadType.PREPEND && retainHistory) {
            return RemoteMediator.MediatorResult.Success(endOfPaginationReached = true)
        }
        val request =
            when (loadType) {
                LoadType.REFRESH -> {
                    PagingRequest.Refresh
                }

                LoadType.APPEND -> {
                    PagingRequest.Append(
                        nextKey(before) ?: return RemoteMediator.MediatorResult.Success(endOfPaginationReached = true),
                    )
                }

                LoadType.PREPEND -> {
                    PagingRequest.Prepend(
                        before.prevKey ?: return RemoteMediator.MediatorResult.Success(endOfPaginationReached = true),
                    )
                }
            }
        val sourceHeads = Json.decodeFromString<Map<String, List<String>>>(before.sourceHeads)
        val boundary = if (loadType == LoadType.REFRESH && retainHistory) sourceHeads else emptyMap()
        val refreshWithoutGap =
            refreshSession
                ?.refreshedSources
                .orEmpty()
                .takeIf {
                    retainHistory && loadType == LoadType.REFRESH && it.isNotEmpty() && dao.getFirstRow(pagingKey) != null
                }.orEmpty()
        val result =
            fetchPage(
                pageSize = pageSize,
                request = request,
                boundary = boundary,
                checkCachedItems = retainHistory && loadType == LoadType.REFRESH,
                refreshWithoutGap = refreshWithoutGap,
            )
        val mapped =
            TimelinePagingMapper.toDb(
                result.data,
                pagingKey,
                sortIds = result.data.map { item -> homeSortId(item) },
            )
        val requestContext = currentCoroutineContext()
        // Finish the commit and session update together if cancellation arrives during commit.
        withContext(NonCancellable) {
            var nextKeyCache: CachedNextKey? = null
            val committed =
                database.connect {
                    requestContext.ensureActive()
                    if (dao.getPagingKeyMetadata(pagingKey) != before) return@connect false
                    val first = dao.getFirstRow(pagingKey)
                    val writeOutcome =
                        if (retainHistory) {
                            retainedWriter.writePage(
                                loadType = loadType,
                                request = request,
                                result = result,
                                mapped = mapped,
                                first = first,
                                boundary = boundary,
                                continuationIdentity = ::continuationIdentity,
                                mergeTailContinuation = ::mergeTailContinuation,
                            )
                        } else {
                            replaceWriter.write(request, mapped)
                            RetainedHistoryGapWriter.PageWriteOutcome(updateTail = false, updatedTail = null)
                        }
                    val nextKey = if (writeOutcome.updateTail) writeOutcome.updatedTail else result.nextKey
                    val keepNextKey =
                        loadType == LoadType.PREPEND ||
                            (loadType == LoadType.REFRESH && retainHistory && first != null && !writeOutcome.updateTail)
                    dao.updatePage(
                        pagingKey = pagingKey,
                        nextKey = nextKey,
                        keepNextKey = keepNextKey,
                        prevKey = if (loadType == LoadType.APPEND) before.prevKey else result.previousKey,
                        sourceHeads =
                            Json.encodeToString(
                                if (loadType == LoadType.REFRESH) boundary + result.sourceHeads else result.sourceHeads + sourceHeads,
                            ),
                        accountKeys = Json.encodeToString(accountKeys),
                    )
                    beforeCommitInTransaction()
                    requestContext.ensureActive()
                    if (mixedSource != null && !keepNextKey) {
                        nextKeyCache = dao.getPagingKeyMetadata(pagingKey)?.let { CachedNextKey(it, nextKey) }
                    }
                    true
                }
            if (committed) {
                cachedNextKey.store(nextKeyCache)
                if (loadType == LoadType.REFRESH) refreshSession?.refreshedSources?.addAll(result.refreshedSources)
                onBatchPersisted(mapped)
            }
            check(committed) { "Timeline changed while loading; retry" }
        }
        result.sourceFailures.forEach(notifyError)
        return RemoteMediator.MediatorResult.Success(if (loadType == LoadType.REFRESH) false else result.nextKey == null)
    }

    /** Loads exactly one logical page; the gap itself is the compare-and-set token. */
    override suspend fun loadGap(
        gap: UiTimelineV2.Gap,
        pageSize: Int,
    ): GapLoadResult {
        check(retainHistory)
        return retainedWriter.loadGap(
            gap = gap,
            pageSize = pageSize,
            fetchPage = { request, boundary, checkCached -> fetchPage(pageSize, request, boundary, checkCached) },
            homeSortId = ::homeSortId,
            continuationIdentity = ::continuationIdentity,
            mergeTailContinuation = { updates -> mergeTailContinuation(updates) },
            notifyError = notifyError,
            onBatchPersisted = onBatchPersisted,
        )
    }

    private suspend fun fetchPage(
        pageSize: Int,
        request: PagingRequest,
        boundary: Map<String, List<String>>,
        checkCachedItems: Boolean,
        refreshWithoutGap: Set<String> = emptySet(),
    ): SyncFetchResult {
        val tailSortId =
            if (ordersByTime && checkCachedItems && request is PagingRequest.Refresh) {
                database.pagingTimelineDao().getPreviousSortId(pagingKey, null)
            } else {
                null
            }
        val result =
            if (mixedSource != null) {
                mixedSource.fetchSyncPage(
                    pageSize = pageSize,
                    request = request,
                    options =
                        MixedFetchOptions(
                            cachedItemKeys = { if (checkCachedItems) retainedWriter.cachedItemKeys(it) else emptySet() },
                            refreshWithoutGap = refreshWithoutGap,
                            publishAll =
                                checkCachedItems &&
                                    (
                                        request is PagingRequest.Append ||
                                            boundary.isNotEmpty() ||
                                            database.pagingTimelineDao().anyPaging(pagingKey)
                                    ),
                            boundary = boundary,
                            // Keep older refresh posts buffered until ordinary pagination reaches them.
                            canPublish = { tailSortId == null || checkNotNull(homeSortId(it)) <= tailSortId },
                        ),
                )
            } else {
                loader
                    .load(pageSize, request)
                    .let { response ->
                        val join =
                            if (loader.canJoinTimeline) {
                                response.data.indexOfFirst { it.stableItemKey in boundary[loader.pagingKey].orEmpty() }
                            } else {
                                -1
                            }
                        val pageIsCached =
                            checkCachedItems && request is PagingRequest.Append && join < 0 && loader.pagingKey !in refreshWithoutGap &&
                                response.nextKey != null && response.data.isNotEmpty() &&
                                response.continuationFailure == null && response.sourceFailures.isEmpty() &&
                                retainedWriter.cachedItemKeys(response.data).containsAll(response.data.map { it.stableItemKey })
                        val data = if (join >= 0 && request is PagingRequest.Append) response.data.take(join + 1) else response.data
                        response.copy(
                            data = data,
                            nextKey = if (join >= 0 || pageIsCached || loader.pagingKey in refreshWithoutGap) null else response.nextKey,
                            sourceHeads = mapOf(loader.pagingKey to data.map { it.stableItemKey }),
                            refreshedSources =
                                if (request is PagingRequest.Refresh && loader.refreshGapOncePerSession &&
                                    response.continuationFailure == null && response.sourceFailures.isEmpty()
                                ) {
                                    setOf(loader.pagingKey)
                                } else {
                                    emptySet()
                                },
                        )
                    }.toSyncFetchResult()
            }
        return result.copy(
            data =
                ingestPipeline.process(
                    result.data,
                    TimelineIngestContext(
                        pagingKey = pagingKey,
                        request = request,
                        collapseReplyChains = loader.collapseReplyChains,
                    ),
                ),
        )
    }

    private fun continuationIdentity(cursor: String?): String? = cursor?.let { mixedSource?.continuationIdentity(it) ?: it }

    private suspend fun nextKey(metadata: DbPagingKey): String? {
        // Metadata is read from Room for every load; another writer invalidates this single frontier.
        cachedNextKey.load()?.takeIf { it.metadata == metadata }?.let { return it.nextKey }
        return database.pagingTimelineDao().getNextKey(pagingKey)
    }

    private suspend fun mergeTailContinuation(
        updates: String?,
        refreshedRecommendations: Set<String> = emptySet(),
    ): String? {
        val source = mixedSource ?: return null
        val previous = database.pagingTimelineDao().getNextKey(pagingKey)
        return source.mergeTailContinuation(
            previous,
            updates,
            refreshedRecommendations,
            preserveRecommendations = ordersByTime,
        )
    }

    private suspend fun homeSortId(item: UiTimelineV2): Long? =
        if (retainHistory && !ordersByTime) {
            null
        } else {
            mixedSource?.sortId(item)?.let { if (ordersByTime) it * 2 else it }
        }
}

internal class ReplaceHomeCacheWriter(
    private val database: CacheDatabase,
    private val loader: CacheableRemoteLoader<UiTimelineV2>,
) {
    suspend fun write(
        request: PagingRequest,
        data: List<DbPagingTimelineWithStatus>,
    ) {
        saveStandardTimelineCache(
            database = database,
            pagingKey = loader.pagingKey,
            supportPrepend = loader.supportPrepend,
            request = request,
            data = data,
        )
    }
}

internal class RetainedHistoryGapWriter(
    private val database: CacheDatabase,
    private val loader: CacheableRemoteLoader<UiTimelineV2>,
    private val mixedSource: MixedSyncSource?,
    private val ordersByTime: Boolean,
) {
    private val pagingKey: String
        get() = loader.pagingKey

    data class PageWriteOutcome(
        val updateTail: Boolean,
        val updatedTail: String?,
    )

    suspend fun writePage(
        loadType: LoadType,
        request: PagingRequest,
        result: SyncFetchResult,
        mapped: List<DbPagingTimelineWithStatus>,
        first: DbPagingTimeline?,
        boundary: Map<String, List<String>>,
        continuationIdentity: (String?) -> String?,
        mergeTailContinuation: suspend (String?, Set<String>) -> String?,
    ): PageWriteOutcome {
        val dao = database.pagingTimelineDao()
        val (gapNext, tailUpdates) =
            if (loadType == LoadType.REFRESH && first != null && mixedSource != null) {
                mixedSource.splitContinuation(result.nextKey, boundary.keys)
            } else {
                result.nextKey to null
            }
        val refreshedRecommendations =
            result.refreshedRecommendations
                .takeIf { loadType == LoadType.REFRESH && first != null }
                .orEmpty()
        val updateTail = tailUpdates != null || refreshedRecommendations.isNotEmpty()
        val updatedTail = if (updateTail) mergeTailContinuation(tailUpdates, refreshedRecommendations) else null
        if (loadType == LoadType.APPEND && result.nextKey != null) {
            val existing = existingRows(mapped)
            check(
                continuationIdentity(result.nextKey) != continuationIdentity((request as PagingRequest.Append).nextKey) ||
                    mapped.any { it.timeline._id !in existing },
            ) {
                "Timeline continuation did not advance"
            }
        }
        val existing = existingRows(mapped)
        val hasNewHead =
            mapped.any {
                it.timeline._id !in existing && (!ordersByTime || first == null || it.timeline.sortId < first.sortId)
            }
        val gap =
            if (loadType == LoadType.REFRESH && first != null && hasNewHead && gapNext != null) {
                UiTimelineV2.Gap(
                    statusKey = MicroBlogKey(Uuid.random().toString(), "timeline-gap"),
                    createdAt = Clock.System.now().toUi(),
                    nextKey = gapNext,
                    lowerBound = boundary,
                )
            } else {
                null
            }
        val gapRows = if (gap != null) TimelinePagingMapper.toDb(listOf(gap), pagingKey) else emptyList()
        if (ordersByTime) {
            // Post ranks are even; a Gap occupies the slot just before its old lower neighbour.
            saveToDatabase(
                database,
                mapped +
                    gapRows.map {
                        it.copy(timeline = it.timeline.copy(sortId = checkNotNull(first).sortId - 1))
                    },
            )
        } else {
            val overlap = if (gapRows.isNotEmpty()) existing.values.maxByOrNull { it.sortId } else null
            savePreservingOrder(
                mapped + if (overlap == null) gapRows else emptyList(),
                beforeId = first?.takeIf { loadType == LoadType.REFRESH }?._id,
            )
            if (overlap != null) {
                // The continuation follows every cached item in this page, even on ranked overlap.
                savePreservingOrder(gapRows, dao.getRowAfter(pagingKey, overlap._id)?._id)
            }
        }
        return PageWriteOutcome(updateTail = updateTail, updatedTail = updatedTail)
    }

    suspend fun loadGap(
        gap: UiTimelineV2.Gap,
        pageSize: Int,
        fetchPage: suspend (PagingRequest, Map<String, List<String>>, Boolean) -> SyncFetchResult,
        homeSortId: suspend (UiTimelineV2) -> Long?,
        continuationIdentity: (String?) -> String?,
        mergeTailContinuation: suspend (String?) -> String?,
        notifyError: (Throwable) -> Unit,
        onBatchPersisted: (List<DbPagingTimelineWithStatus>) -> Unit,
    ): GapLoadResult {
        val dao = database.pagingTimelineDao()
        val key = dao.getPagingKeyMetadata(pagingKey) ?: return GapLoadResult()
        val gapRow = TimelinePagingMapper.toDb(listOf(gap), pagingKey).single().timeline
        if (dao.getRow(pagingKey, gapRow._id) == null) return GapLoadResult()
        var migratedTail: String? = null
        val result =
            try {
                if (ordersByTime && mixedSource != null) {
                    val pending = mixedSource.drainPendingSync(gap.nextKey)
                    val (continuation, tail) = mixedSource.splitContinuation(pending.nextKey, gap.lowerBound.keys)
                    migratedTail = tail
                    val loaded =
                        continuation?.let {
                            fetchPage(PagingRequest.Append(it), gap.lowerBound, true)
                        } ?: SyncFetchResult()
                    loaded.copy(
                        data = (pending.data + loaded.data).distinctBy { it.stableItemKey },
                        sourceHeads = loaded.sourceHeads + pending.sourceHeads,
                    )
                } else if (hasJoinedSingleSourceGap(gap, gapRow._id)) {
                    SyncFetchResult()
                } else {
                    fetchPage(PagingRequest.Append(gap.nextKey), gap.lowerBound, true)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                notifyError(error)
                throw error
            }
        val mapped = TimelinePagingMapper.toDb(result.data, pagingKey, sortIds = result.data.map { homeSortId(it) })
        var insertedKeys = emptyList<String>()
        val committed =
            database.connect {
                currentCoroutineContext().ensureActive()
                val currentKey = dao.getPagingKeyMetadata(pagingKey) ?: return@connect false
                if (currentKey.generation != key.generation) return@connect false
                val row = dao.getRow(pagingKey, gapRow._id) ?: return@connect false
                val current =
                    database
                        .statusDao()
                        .getWithReferencesSync(gap.statusKey, AccountType.Guest)
                        ?.status
                        ?.data
                        ?.content as? UiTimelineV2.Gap ?: return@connect false
                if (current.revision != gap.revision || current.nextKey != gap.nextKey) return@connect false
                val (gapNext, tailUpdates) =
                    if (mixedSource != null) {
                        mixedSource.splitContinuation(result.nextKey, gap.lowerBound.keys)
                    } else {
                        result.nextKey to null
                    }
                val combinedTail =
                    if (migratedTail != null && mixedSource != null) {
                        mixedSource.mergeTailContinuation(migratedTail, tailUpdates)
                    } else {
                        tailUpdates
                    }
                val updateTail = combinedTail != null
                val updatedTail = if (updateTail) mergeTailContinuation(combinedTail) else null
                val existing = existingRows(mapped)
                val overlap = existing.values.maxByOrNull { it.sortId }?.takeIf { it.sortId > row.sortId }
                check(
                    continuationIdentity(gapNext) != continuationIdentity(gap.nextKey) || mapped.any { it.timeline._id !in existing },
                ) {
                    "Timeline continuation did not advance"
                }
                if (ordersByTime) saveToDatabase(database, mapped) else savePreservingOrder(mapped, row._id)
                insertedKeys = mapped.filter { it.timeline._id !in existing }.map { "${pagingKey}_${it.timeline.statusId}" }.distinct()
                if (gapNext == null) {
                    dao.delete(listOf(row))
                    database.statusDao().delete(gap.statusKey, AccountType.Guest)
                } else {
                    val next = gap.copy(nextKey = gapNext, revision = gap.revision + 1)
                    val nextRow = TimelinePagingMapper.toDb(listOf(next), pagingKey).single()
                    if (!ordersByTime && overlap != null) {
                        dao.delete(listOf(row))
                        savePreservingOrder(listOf(nextRow), dao.getRowAfter(pagingKey, overlap._id)?._id)
                    } else {
                        saveToDatabase(
                            database,
                            listOf(
                                nextRow.copy(
                                    timeline =
                                        nextRow.timeline.copy(
                                            sortId = checkNotNull(dao.getRow(pagingKey, row._id)).sortId,
                                        ),
                                ),
                            ),
                        )
                    }
                }
                val sourceHeads = Json.decodeFromString<Map<String, List<String>>>(currentKey.sourceHeads)
                val updatedHeads = result.sourceHeads + sourceHeads
                if (updatedHeads != sourceHeads || updateTail) {
                    dao.updatePage(
                        pagingKey = pagingKey,
                        nextKey = updatedTail,
                        keepNextKey = !updateTail,
                        prevKey = currentKey.prevKey,
                        sourceHeads = Json.encodeToString(updatedHeads),
                        accountKeys = currentKey.accountKeys,
                    )
                }
                true
            }
        if (committed) {
            onBatchPersisted(mapped)
        }
        result.sourceFailures.forEach(notifyError)
        return GapLoadResult(insertedKeys, result.continuationFailure)
    }

    suspend fun cachedItemKeys(items: List<UiTimelineV2>): Set<String> {
        if (items.isEmpty()) return emptySet()
        val mapped = TimelinePagingMapper.toDb(items, pagingKey)
        val existing = existingRows(mapped)
        return items.filterIndexed { index, _ -> mapped[index].timeline._id in existing }.mapTo(hashSetOf()) { it.stableItemKey }
    }

    private suspend fun existingRows(data: List<DbPagingTimelineWithStatus>): Map<String, DbPagingTimeline> =
        data
            .map { it.timeline.statusId }
            .distinct()
            .chunked(500)
            .flatMap {
                database.pagingTimelineDao().getByPagingKeyAndStatusIds(pagingKey, it)
            }.associateBy { it._id }

    private suspend fun hasJoinedSingleSourceGap(
        gap: UiTimelineV2.Gap,
        gapId: String,
    ): Boolean {
        if (mixedSource != null || !loader.canJoinTimeline) return false
        val statusIds = gap.lowerBound[loader.pagingKey].orEmpty().mapNotNull(::boundaryStatusId)
        if (statusIds.isEmpty()) return false
        return database.withReadTransaction {
            val dao = database.pagingTimelineDao()
            val row = dao.getRow(pagingKey, gapId) ?: return@withReadTransaction false
            // Legacy ordered sources could advance their Gap beyond an already cached lower boundary.
            statusIds.chunked(500).any { ids ->
                dao.getByPagingKeyAndStatusIds(pagingKey, ids).any {
                    !it.isGap && it.notificationKey == null &&
                        it.sortId < row.sortId
                }
            }
        }
    }

    private fun boundaryStatusId(key: String): String? {
        // Post and Feed boundaries use length-prefixed stable identities; unknown formats keep loading.
        val parts = mutableListOf<String>()
        var offset = 0
        while (offset < key.length && parts.size < 6) {
            val separator = key.indexOf(':', offset)
            if (separator < 0) return null
            val length = key.substring(offset, separator).toIntOrNull() ?: return null
            offset = separator + 1
            if (length < 0 || length > key.length - offset) return null
            parts += key.substring(offset, offset + length)
            offset += length
        }
        if (offset != key.length || parts.size < 4) return null
        val kind = parts[parts.size - 3]
        if (kind != "post" && kind != "feed") return null
        val account: DbAccountType =
            when {
                parts.size == 4 && parts[0] == "guest" -> AccountType.Guest
                parts.size == 5 && parts[0] == "guest_host" -> AccountType.GuestHost(parts[1])
                parts.size == 6 && parts[0] == "guest_plugin" -> AccountType.GuestPlugin(parts[1], parts[2])
                parts.size == 6 && parts[0] == "specific" -> AccountType.Specific(MicroBlogKey(parts[1], parts[2]))
                else -> return null
            }
        return DbStatus.createId(account, MicroBlogKey(parts[parts.size - 2], parts.last()))
    }

    private suspend fun savePreservingOrder(
        data: List<DbPagingTimelineWithStatus>,
        beforeId: String?,
    ) {
        val dao = database.pagingTimelineDao()
        var existing = existingRows(data)
        val count = data.distinctBy { it.timeline._id }.count { it.timeline._id !in existing }
        var upper = beforeId?.let { dao.getRow(pagingKey, it)?.sortId }
        var lower = dao.getPreviousSortId(pagingKey, upper)
        val step = 1_000_000L
        if ((upper != null && lower != null && upper - lower <= count) ||
            (upper != null && upper < Long.MIN_VALUE + (count + 1L) * step) ||
            (lower != null && lower > Long.MAX_VALUE - (count + 1L) * step)
        ) {
            // Only rebalance ranks when an insertion interval is exhausted; row IDs never change.
            dao.insertAll(dao.getByPagingKey(pagingKey).mapIndexed { index, row -> row.copy(sortId = index.toLong() * step) })
            existing = existingRows(data)
            upper = beforeId?.let { dao.getRow(pagingKey, it)?.sortId }
            lower = dao.getPreviousSortId(pagingKey, upper)
        }
        val stride = if (upper != null && lower != null) (upper - lower) / (count + 1L) else step
        var rank = lower ?: ((upper ?: 0L) - (count + 1L) * stride)
        saveToDatabase(
            database,
            data.distinctBy { it.timeline._id }.map { item ->
                val sortId = existing[item.timeline._id]?.sortId ?: (rank + stride).also { rank = it }
                item.copy(timeline = item.timeline.copy(sortId = sortId))
            },
        )
    }
}
