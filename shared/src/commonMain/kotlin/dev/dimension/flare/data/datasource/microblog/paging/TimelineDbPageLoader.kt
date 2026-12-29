@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.dimension.flare.data.datasource.microblog.paging

import androidx.room3.withReadTransaction
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.cache.dao.DbTimelinePageIdentity
import dev.dimension.flare.data.database.cache.dao.DbTimelineRootRow
import dev.dimension.flare.data.database.cache.dao.PagingTimelineDao
import dev.dimension.flare.data.database.cache.dao.getTimelineItemsInCurrentTransaction
import dev.dimension.flare.data.database.cache.dao.getTimelinePageInCurrentTransaction
import dev.dimension.flare.data.database.cache.dao.hydrateTimelineRows
import dev.dimension.flare.data.database.cache.model.DbPagingTimeline
import dev.dimension.flare.data.database.observeReaderFirstInvalidations
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.ui.model.TimelineReadingPosition
import dev.dimension.flare.ui.model.UiProfile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicReference

internal const val MAX_INITIAL_RESTORE_LOAD_SIZE = 500

internal data class RetainedRefreshAnchor(
    val timelineId: String,
    val minRevision: Long? = null,
)

internal class TimelineDbPageCache {
    private val mutex = Mutex()
    private val pendingRefreshAnchors = AtomicReference<Set<RetainedRefreshAnchor>>(emptySet())
    private val appliedRefreshAnchors = AtomicReference<Set<RetainedRefreshAnchor>>(emptySet())
    private var snapshot = Snapshot()
    private val canonicalProfiles = HashMap<MicroBlogKey, UiProfile>()

    fun retainRefreshAnchor(anchor: RetainedRefreshAnchor) {
        while (true) {
            val current = pendingRefreshAnchors.load()
            if (anchor in current) return
            if (pendingRefreshAnchors.compareAndSet(current, current + anchor)) return
        }
    }

    fun revokeRefreshAnchor(anchor: RetainedRefreshAnchor) {
        removeAnchors(pendingRefreshAnchors, setOf(anchor))
        removeAnchors(appliedRefreshAnchors, setOf(anchor))
    }

    fun markRefreshPresented() {
        val applied = appliedRefreshAnchors.exchange(emptySet())
        if (applied.isEmpty()) return
        removeAnchors(pendingRefreshAnchors, applied)
    }

    suspend fun hasCurrentWindowChanged(
        dao: PagingTimelineDao,
        pagingKey: String,
    ): Boolean =
        mutex.withLock {
            if (!snapshot.loaded) {
                return@withLock true
            }
            val currentRevision = dao.getTimelineRevision(pagingKey)
            if (currentRevision == snapshot.timelineRevision && (currentRevision != null || snapshot.size == 0)) {
                return@withLock false
            }
            val identities =
                dao.getTimelinePageIdentities(
                    pagingKey = pagingKey,
                    offset = 0,
                    limit = snapshot.size + 1,
                )
            val changed = !snapshot.matches(identities)
            if (!changed) {
                snapshot.updateTimelineRevision(currentRevision)
            }
            changed
        }

    suspend fun load(
        database: CacheDatabase,
        pagingKey: String,
        offset: Int,
        limit: Int,
        refreshKey: OffsetFromStartPagingKey.Refresh? = null,
    ): List<TimelinePageItem> =
        mutex.withLock {
            var appliedInRead = emptyList<RetainedRefreshAnchor>()
            val items =
                database.withReadTransaction {
                    val dao = database.pagingTimelineDao()
                    val timelineRevision = if (offset == 0) dao.getTimelineRevision(pagingKey) else null
                    // Relocate only refreshes, in the same snapshot as the page read; cold starts keep their normal limit.
                    val baseLimit =
                        if (refreshKey?.anchorId != null) {
                            maxOf(
                                limit,
                                dao.getTimelineSizeThrough(pagingKey, refreshKey.anchorId) + limit - refreshKey.anchorPosition - 1,
                            )
                        } else {
                            limit
                        }
                    val trailingCount =
                        if (refreshKey?.anchorId != null) {
                            maxOf(1, limit - refreshKey.anchorPosition - 1)
                        } else {
                            maxOf(1, limit)
                        }
                    val refreshLimit =
                        if (offset == 0) {
                            appliedInRead = eligibleRefreshAnchors(timelineRevision)
                            resolveRetainedRefreshLimit(dao, pagingKey, baseLimit, trailingCount, appliedInRead)
                        } else {
                            baseLimit
                        }
                    loadPage(
                        dao = dao,
                        pagingKey = pagingKey,
                        offset = offset,
                        limit = refreshLimit,
                        timelineRevision = timelineRevision,
                    ).items
                }
            recordAppliedRefreshAnchors(appliedInRead)
            items
        }

    suspend fun loadInitialWithRestoreHint(
        database: CacheDatabase,
        pagingKey: String,
        defaultLimit: Int,
        restoreTarget: TimelineReadingPosition?,
    ): InitialPageLoad<TimelinePageItem> =
        mutex.withLock {
            var appliedInRead = emptyList<RetainedRefreshAnchor>()
            val page =
                database.withReadTransaction {
                    val dao = database.pagingTimelineDao()
                    val timelineRevision = dao.getTimelineRevision(pagingKey)
                    val baseLimit =
                        resolveInitialLimit(
                            dao = dao,
                            pagingKey = pagingKey,
                            defaultLimit = defaultLimit,
                            restoreTarget = restoreTarget,
                        )
                    appliedInRead = eligibleRefreshAnchors(timelineRevision)
                    val effectiveLimit =
                        resolveRetainedRefreshLimit(dao, pagingKey, baseLimit, maxOf(1, defaultLimit), appliedInRead)
                    loadPage(
                        dao = dao,
                        pagingKey = pagingKey,
                        offset = 0,
                        limit = effectiveLimit,
                        timelineRevision = timelineRevision,
                    )
                }
            recordAppliedRefreshAnchors(appliedInRead)
            page
        }

    private fun eligibleRefreshAnchors(timelineRevision: Long?): List<RetainedRefreshAnchor> {
        val current = pendingRefreshAnchors.load()
        if (current.isEmpty()) return emptyList()
        return current.filter { anchor ->
            anchor.minRevision == null || (timelineRevision != null && timelineRevision >= anchor.minRevision)
        }
    }

    private suspend fun resolveRetainedRefreshLimit(
        dao: PagingTimelineDao,
        pagingKey: String,
        baseLimit: Int,
        trailingCount: Int,
        anchors: List<RetainedRefreshAnchor>,
    ): Int {
        if (anchors.isEmpty()) return baseLimit
        var resolved = baseLimit
        for (anchor in anchors) {
            val sizeThrough = dao.getTimelineSizeThrough(pagingKey, anchor.timelineId)
            if (sizeThrough > 0) {
                resolved = maxOf(resolved, sizeThrough + trailingCount)
            }
        }
        return resolved
    }

    private fun recordAppliedRefreshAnchors(anchors: List<RetainedRefreshAnchor>) {
        if (anchors.isEmpty()) return
        val added = anchors.toSet()
        while (true) {
            val current = appliedRefreshAnchors.load()
            val updated = current + added
            if (updated == current || appliedRefreshAnchors.compareAndSet(current, updated)) return
        }
    }

    private fun removeAnchors(
        target: AtomicReference<Set<RetainedRefreshAnchor>>,
        anchors: Set<RetainedRefreshAnchor>,
    ) {
        if (anchors.isEmpty()) return
        while (true) {
            val current = target.load()
            val remaining = current - anchors
            if (remaining == current || target.compareAndSet(current, remaining)) return
        }
    }

    private suspend fun loadPage(
        dao: PagingTimelineDao,
        pagingKey: String,
        offset: Int,
        limit: Int,
        timelineRevision: Long?,
    ): InitialPageLoad<TimelinePageItem> {
        if (offset == 0 && !snapshot.loaded) {
            return loadColdFirstPage(dao, pagingKey, limit, timelineRevision)
        }
        val cursor = snapshot.lastIdentity
        if (offset > 0 && snapshot.size == offset && cursor != null) {
            return loadSequentialAppend(dao, pagingKey, cursor, limit)
        }

        val identityRows =
            dao.getTimelinePageIdentities(
                pagingKey = pagingKey,
                offset = offset,
                limit = limit + 1,
            )
        val pageSize = minOf(limit, identityRows.size)
        val pageIdentities = ArrayList<DbTimelinePageIdentity>(pageSize)
        repeat(pageSize) { pageIdentities += identityRows[it] }
        if (pageIdentities.isEmpty()) {
            if (offset == 0) {
                snapshot.replace(emptyList(), emptyList(), identityRows.firstOrNull(), timelineRevision)
                canonicalProfiles.clear()
            }
            return InitialPageLoad(emptyList(), hasMore = false)
        }

        if (offset == 0) {
            val missing = pageIdentities.filter { snapshot[it] == null }
            val data =
                if (missing.size == pageIdentities.size) {
                    loadProjectedPage(dao, pagingKey, offset, limit, pageIdentities)
                } else {
                    // Batch scattered changes together so query count and shared references do not grow per range.
                    val fetched =
                        TimelinePagingMapper.toPageItems(
                            items = dao.getTimelineItemsInCurrentTransaction(pagingKey, missing.map { it.timelineId }),
                            identities = missing,
                            pagingKey = pagingKey,
                            canonicalProfiles = canonicalProfiles,
                        )
                    val newItems = fetched.iterator()
                    pageIdentities.mapTo(ArrayList(pageIdentities.size)) { identity ->
                        snapshot[identity] ?: newItems.next()
                    }
                }
            val retainedIdentities =
                if (data.size == pageIdentities.size) pageIdentities else pageIdentities.take(data.size)
            val nextIdentity = identityRows.getOrNull(data.size)
            snapshot.replace(
                identities = retainedIdentities,
                data = data,
                nextIdentity = nextIdentity,
                timelineRevision = timelineRevision,
            )
            TimelinePagingMapper.rebuildCanonicalProfiles(data, canonicalProfiles)
            return InitialPageLoad(data, hasMore = nextIdentity != null)
        }

        val data =
            loadProjectedPage(
                dao = dao,
                pagingKey = pagingKey,
                offset = offset,
                limit = limit,
                identities = pageIdentities,
            )
        val nextIdentity = identityRows.getOrNull(pageIdentities.size)
        if (snapshot.size == offset && data.size == pageIdentities.size) {
            snapshot.append(
                identities = pageIdentities,
                data = data,
                nextIdentity = nextIdentity,
            )
        }
        return InitialPageLoad(data, hasMore = nextIdentity != null)
    }

    private suspend fun loadColdFirstPage(
        dao: PagingTimelineDao,
        pagingKey: String,
        limit: Int,
        timelineRevision: Long?,
    ): InitialPageLoad<TimelinePageItem> {
        val roots = dao.getTimelineRootRows(pagingKey = pagingKey, offset = 0, limit = limit)
        if (roots.isEmpty()) {
            snapshot.replace(emptyList(), emptyList(), null, timelineRevision)
            canonicalProfiles.clear()
            return InitialPageLoad(emptyList(), hasMore = false)
        }
        val pageIdentities = roots.map { it.toPageIdentity() }
        val data =
            TimelinePagingMapper.toPageItems(
                items = dao.hydrateTimelineRows(pagingKey, roots),
                identities = pageIdentities,
                pagingKey = pagingKey,
                canonicalProfiles = canonicalProfiles,
            )
        val retainedIdentities =
            if (data.size == pageIdentities.size) pageIdentities else pageIdentities.take(data.size)
        val nextIdentity =
            if (roots.size < limit || retainedIdentities.isEmpty()) {
                null
            } else {
                val last = retainedIdentities.last()
                dao.getTimelinePageIdentitiesAfter(pagingKey, last.sortId, last.timelineId, 1).firstOrNull()
            }
        snapshot.replace(
            identities = retainedIdentities,
            data = data,
            nextIdentity = nextIdentity,
            timelineRevision = timelineRevision,
        )
        TimelinePagingMapper.rebuildCanonicalProfiles(data, canonicalProfiles)
        return InitialPageLoad(data, hasMore = nextIdentity != null)
    }

    private suspend fun loadSequentialAppend(
        dao: PagingTimelineDao,
        pagingKey: String,
        cursor: DbTimelinePageIdentity,
        limit: Int,
    ): InitialPageLoad<TimelinePageItem> {
        val roots =
            dao.getTimelineRootRowsAfter(
                pagingKey = pagingKey,
                afterSortId = cursor.sortId,
                afterTimelineId = cursor.timelineId,
                limit = limit,
            )
        if (roots.isEmpty()) {
            return InitialPageLoad(emptyList(), hasMore = false)
        }
        val pageIdentities = roots.map { it.toPageIdentity() }
        val data =
            TimelinePagingMapper.toPageItems(
                items = dao.hydrateTimelineRows(pagingKey, roots),
                identities = pageIdentities,
                pagingKey = pagingKey,
                canonicalProfiles = canonicalProfiles,
            )
        val nextIdentity =
            if (roots.size < limit || pageIdentities.isEmpty()) {
                null
            } else {
                val last = pageIdentities.last()
                dao.getTimelinePageIdentitiesAfter(pagingKey, last.sortId, last.timelineId, 1).firstOrNull()
            }
        if (data.size == pageIdentities.size) {
            snapshot.append(
                identities = pageIdentities,
                data = data,
                nextIdentity = nextIdentity,
            )
        }
        return InitialPageLoad(data, hasMore = nextIdentity != null)
    }

    private suspend fun resolveInitialLimit(
        dao: PagingTimelineDao,
        pagingKey: String,
        defaultLimit: Int,
        restoreTarget: TimelineReadingPosition?,
    ): Int {
        if (restoreTarget == null || (restoreTarget.index <= 0 && restoreTarget.itemKey == null)) {
            return defaultLimit
        }
        if (defaultLimit >= MAX_INITIAL_RESTORE_LOAD_SIZE) {
            return defaultLimit
        }
        val requiredPrefix =
            restoreTarget.itemKey
                ?.let { itemKey ->
                    val timelineId = resolveTimelineId(pagingKey, itemKey)
                    dao.getTimelineSizeThrough(pagingKey, timelineId).takeIf { it > 0 }?.toLong()
                } ?: (restoreTarget.index.coerceAtLeast(0).toLong() + 1L)
        return (requiredPrefix + defaultLimit.toLong())
            .coerceIn(defaultLimit.toLong(), MAX_INITIAL_RESTORE_LOAD_SIZE.toLong())
            .toInt()
    }

    private fun resolveTimelineId(
        pagingKey: String,
        itemKey: String,
    ): String =
        if (itemKey.startsWith("${pagingKey}_")) {
            DbPagingTimeline.createId(pagingKey, itemKey.removePrefix("${pagingKey}_"))
        } else {
            itemKey
        }

    private fun DbTimelineRootRow.toPageIdentity(): DbTimelinePageIdentity =
        DbTimelinePageIdentity(
            statusId = timeline.statusId,
            sortId = timeline.sortId,
            messageRenderHash = timeline.messageRenderHash,
            contentRevision = timeline.contentRevision,
            timelineId = timeline._id,
        )

    private suspend fun loadProjectedPage(
        dao: PagingTimelineDao,
        pagingKey: String,
        offset: Int,
        limit: Int,
        identities: List<DbTimelinePageIdentity>,
    ): List<TimelinePageItem> =
        TimelinePagingMapper.toPageItems(
            items = dao.getTimelinePageInCurrentTransaction(pagingKey, offset, limit),
            identities = identities,
            pagingKey = pagingKey,
            canonicalProfiles = canonicalProfiles,
        )

    private class Snapshot {
        var loaded: Boolean = false
            private set
        var size: Int = 0
            private set
        var timelineRevision: Long? = null
            private set
        var lastIdentity: DbTimelinePageIdentity? = null
            private set
        private var nextIdentity: DbTimelinePageIdentity? = null
        private var segments = ArrayList<Segment>()
        private var itemByIdentity = HashMap<DbTimelinePageIdentity, TimelinePageItem>()

        operator fun get(identity: DbTimelinePageIdentity): TimelinePageItem? = itemByIdentity[identity]

        fun updateTimelineRevision(timelineRevision: Long?) {
            this.timelineRevision = timelineRevision
        }

        fun replace(
            identities: List<DbTimelinePageIdentity>,
            data: List<TimelinePageItem>,
            nextIdentity: DbTimelinePageIdentity?,
            timelineRevision: Long?,
        ) {
            loaded = true
            this.timelineRevision = timelineRevision
            segments = ArrayList(1)
            itemByIdentity = HashMap(data.size * 4 / 3 + 1)
            size = 0
            lastIdentity = null
            if (data.isNotEmpty()) {
                append(identities, data, nextIdentity)
            } else {
                this.nextIdentity = nextIdentity
            }
        }

        fun append(
            identities: List<DbTimelinePageIdentity>,
            data: List<TimelinePageItem>,
            nextIdentity: DbTimelinePageIdentity?,
        ) {
            require(identities.size == data.size)
            if (data.isNotEmpty()) {
                segments += Segment(identities)
                identities.forEachIndexed { index, identity -> itemByIdentity[identity] = data[index] }
                size += data.size
                lastIdentity = identities.last()
            }
            this.nextIdentity = nextIdentity
        }

        fun matches(identityRows: List<DbTimelinePageIdentity>): Boolean {
            if (identityRows.getOrNull(size) != nextIdentity) {
                return false
            }
            if (identityRows.size < size) {
                return false
            }
            var index = 0
            segments.forEach { segment ->
                segment.identities.forEach { identity ->
                    if (identityRows[index++] != identity) {
                        return false
                    }
                }
            }
            return true
        }

        private data class Segment(
            val identities: List<DbTimelinePageIdentity>,
        )
    }
}

internal class TimelineDbPageLoader(
    private val database: CacheDatabase,
    private val pagingKey: String,
    private val pageCache: TimelineDbPageCache,
    private val initialRestoreTarget: (suspend () -> TimelineReadingPosition?)? = null,
) : OffsetFromStartPageLoader<TimelinePageItem> {
    override fun refreshAnchorId(item: TimelinePageItem): String = item.identity.timelineId

    override suspend fun loadInitial(limit: Int): InitialPageLoad<TimelinePageItem> {
        // Read DataStore before entering SQLite withReadTransaction so I/O never holds a DB reader connection open.
        val restoreTarget = initialRestoreTarget?.invoke()
        return pageCache.loadInitialWithRestoreHint(
            database = database,
            pagingKey = pagingKey,
            defaultLimit = limit,
            restoreTarget = restoreTarget,
        )
    }

    override suspend fun loadRefresh(key: OffsetFromStartPagingKey.Refresh): List<TimelinePageItem> =
        pageCache.load(database, pagingKey, offset = 0, limit = key.limit, refreshKey = key)

    override suspend fun load(
        offset: Int,
        limit: Int,
    ): List<TimelinePageItem> =
        pageCache.load(
            database = database,
            pagingKey = pagingKey,
            offset = offset,
            limit = limit,
        )

    override fun observeInvalidations(invalidate: () -> Unit): PageInvalidationSubscription {
        val dao = database.pagingTimelineDao()
        val hasChanged: suspend () -> Boolean = {
            pageCache.hasCurrentWindowChanged(dao = dao, pagingKey = pagingKey)
        }
        val handle =
            database.observeReaderFirstInvalidations(
                "DbPagingTimeline",
                "DbStatus",
                "status_reference",
                "timeline_item_presentation_reference",
                "DbTranslation",
                hasChangedOnReconcile = hasChanged,
                hasChangedOnInvalidation = hasChanged,
                invalidate = invalidate,
            )
        return PageInvalidationSubscription(
            job = handle.job,
            ready = handle.ready,
            awaitReadyBeforeLoad = false,
            onUnprotectedLoadCompleted = handle::notifyUnprotectedLoadCompleted,
        )
    }
}
