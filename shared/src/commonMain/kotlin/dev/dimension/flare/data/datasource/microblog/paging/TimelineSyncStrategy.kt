package dev.dimension.flare.data.datasource.microblog.paging

import androidx.paging.ExperimentalPagingApi
import androidx.paging.LoadType
import androidx.paging.RemoteMediator
import dev.dimension.flare.common.SnowflakeIdGenerator
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.cache.connect
import dev.dimension.flare.data.database.cache.mapper.saveToDatabase
import dev.dimension.flare.data.database.cache.model.DbPagingKey
import dev.dimension.flare.data.database.cache.model.DbPagingTimelineWithStatus
import dev.dimension.flare.data.database.cache.model.preTranslationStatuses
import dev.dimension.flare.data.translation.PreTranslationService
import dev.dimension.flare.ui.model.UiTimelineV2

internal data class GapLoadResult(
    val insertedKeys: List<String> = emptyList(),
    val failure: Throwable? = null,
)

@OptIn(ExperimentalPagingApi::class)
internal interface TimelineSyncStrategy {
    val pagingKey: String

    suspend fun initialize(): RemoteMediator.InitializeAction

    suspend fun load(
        loadType: LoadType,
        pageSize: Int,
    ): RemoteMediator.MediatorResult
}

internal interface GapLoader {
    suspend fun loadGap(
        gap: UiTimelineV2.Gap,
        pageSize: Int = 20,
    ): GapLoadResult
}

@OptIn(ExperimentalPagingApi::class)
internal class StandardTimelineSyncStrategy(
    private val loader: CacheableRemoteLoader<UiTimelineV2>,
    private val database: CacheDatabase,
    private val notifyError: (Throwable) -> Unit = {},
    private val refreshOnInitialize: suspend () -> Boolean = { true },
    private val forceInitialRefresh: Boolean = false,
    private val ingestPipeline: TimelineIngestPipeline = TimelineIngestPipeline.Default,
    private val onBatchPersisted: (List<DbPagingTimelineWithStatus>) -> Unit = {},
) : TimelineSyncStrategy {
    private val mixedSource: MixedSyncSource? = loader as? MixedSyncSource
    private val ordersByTime: Boolean = mixedSource?.ordersByTime == true
    private var suppressInitialPrepend = false

    override val pagingKey: String
        get() = loader.pagingKey

    override suspend fun initialize(): RemoteMediator.InitializeAction {
        if (forceInitialRefresh || !database.pagingTimelineDao().anyPaging(pagingKey)) {
            return RemoteMediator.InitializeAction.LAUNCH_INITIAL_REFRESH
        }
        val shouldRefresh = refreshOnInitialize()
        suppressInitialPrepend = loader.supportPrepend && !shouldRefresh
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
        }
        val dao = database.pagingTimelineDao()
        val request: PagingRequest =
            when (loadType) {
                LoadType.REFRESH -> {
                    PagingRequest.Refresh
                }

                LoadType.PREPEND -> {
                    val previousKey =
                        dao.getPagingKey(pagingKey)?.prevKey
                            ?: return RemoteMediator.MediatorResult.Success(endOfPaginationReached = true)
                    PagingRequest.Prepend(previousKey)
                }

                LoadType.APPEND -> {
                    val nextKey =
                        dao.getPagingKey(pagingKey)?.nextKey
                            ?: return RemoteMediator.MediatorResult.Success(endOfPaginationReached = true)
                    PagingRequest.Append(nextKey)
                }
            }
        val pageResult = loader.loadThroughPipeline(pagingKey, pageSize, request, ingestPipeline, notifyError)
        val mapped =
            TimelinePagingMapper.toDb(
                data = pageResult.data,
                pagingKey = pagingKey,
                sortIds =
                    pageResult.data.map { item ->
                        mixedSource?.sortId(item)?.let { if (ordersByTime) it * 2 else it }
                    },
            )
        database.connect {
            if (loadType == LoadType.REFRESH) {
                dao.deletePagingKey(pagingKey)
                dao.insertPagingKey(
                    DbPagingKey(
                        pagingKey = pagingKey,
                        nextKey = pageResult.nextKey,
                        prevKey = pageResult.previousKey,
                    ),
                )
            } else if (loadType == LoadType.PREPEND && pageResult.previousKey != null) {
                dao.updatePagingKeyPrevKey(
                    pagingKey = pagingKey,
                    prevKey = pageResult.previousKey,
                )
            } else if (loadType == LoadType.APPEND) {
                dao.updatePagingKeyNextKey(
                    pagingKey = pagingKey,
                    nextKey = pageResult.nextKey,
                )
            }
            saveStandardTimelineCache(database, pagingKey, loader.supportPrepend, request, mapped)
        }
        onBatchPersisted(mapped)
        return RemoteMediator.MediatorResult.Success(
            endOfPaginationReached =
                when (loadType) {
                    LoadType.REFRESH -> false
                    LoadType.PREPEND -> pageResult.previousKey == null
                    LoadType.APPEND -> pageResult.nextKey == null
                },
        )
    }
}

internal suspend fun CacheableRemoteLoader<UiTimelineV2>.loadThroughPipeline(
    pagingKey: String,
    pageSize: Int,
    request: PagingRequest,
    ingestPipeline: TimelineIngestPipeline,
    notifyError: (Throwable) -> Unit,
): PagingResult<UiTimelineV2> =
    load(pageSize = pageSize, request = request).let { result ->
        result.sourceFailures.forEach(notifyError)
        result.copy(
            data =
                ingestPipeline.process(
                    result.data,
                    TimelineIngestContext(
                        pagingKey = pagingKey,
                        request = request,
                        collapseReplyChains = collapseReplyChains,
                    ),
                ),
        )
    }

internal fun PreTranslationService.toBatchPersistedCallback(allowLongText: Boolean): (List<DbPagingTimelineWithStatus>) -> Unit =
    { dataToSave ->
        enqueueStatuses(
            dataToSave
                .flatMap(DbPagingTimelineWithStatus::preTranslationStatuses)
                .distinctBy { it.id },
            allowLongText = allowLongText,
        )
    }

internal suspend fun saveStandardTimelineCache(
    database: CacheDatabase,
    pagingKey: String,
    supportPrepend: Boolean,
    request: PagingRequest,
    data: List<DbPagingTimelineWithStatus>,
) {
    val dao = database.pagingTimelineDao()
    val dataToSave =
        if (request is PagingRequest.Prepend && supportPrepend && data.isNotEmpty()) {
            val minimumSortId = dao.getMinSortId(pagingKey)
            if (minimumSortId != null && minimumSortId >= Long.MIN_VALUE + data.size) {
                val firstSortId = minimumSortId - data.size
                data
                    .sortedBy { it.timeline.sortId }
                    .mapIndexed { index, item ->
                        item.copy(timeline = item.timeline.copy(sortId = firstSortId + index))
                    }
            } else {
                if (minimumSortId != null) {
                    val rebasedRows =
                        dao.getByPagingKey(pagingKey).map { row ->
                            row.copy(sortId = SnowflakeIdGenerator.nextId())
                        }
                    dao.insertAll(rebasedRows)
                }
                data
            }
        } else if (request is PagingRequest.Append && data.isNotEmpty()) {
            // Repeated posts may have fresh content, but moving them to the end
            // shifts the items being read while the next page is loading.
            val existing =
                data
                    .map { it.timeline.statusId }
                    .distinct()
                    .chunked(500)
                    .flatMap { statusIds ->
                        dao.getByPagingKeyAndStatusIds(pagingKey, statusIds)
                    }.associateBy { it._id }
            data.map { item ->
                existing[item.timeline._id]?.let { previous ->
                    item.copy(timeline = item.timeline.copy(sortId = previous.sortId))
                } ?: item
            }
        } else {
            data
        }
    val staleTimelineIdsByPagingKey =
        if (request is PagingRequest.Refresh) {
            val retainedTimelineIds =
                dataToSave
                    .groupBy { it.timeline.pagingKey }
                    .mapValues { (_, rows) -> rows.mapTo(mutableSetOf()) { it.timeline._id } }
            (retainedTimelineIds.keys + pagingKey)
                .associateWith { key ->
                    dao
                        .getIdsByPagingKey(key)
                        .filter { it !in retainedTimelineIds[key].orEmpty() }
                }.filterValues { it.isNotEmpty() }
        } else {
            emptyMap()
        }
    saveToDatabase(database, dataToSave)
    staleTimelineIdsByPagingKey.forEach { (stalePagingKey, ids) ->
        ids.chunked(500).forEach { chunk ->
            dao.deletePresentationReferences(
                pagingKey = stalePagingKey,
                timelineIds = chunk,
            )
            dao.deleteByIds(chunk)
        }
    }
}
