package dev.dimension.flare.ui.presenter.pipeline

import androidx.paging.LoadState
import dev.dimension.flare.common.PagingItems
import dev.dimension.flare.common.PagingSnapshot
import dev.dimension.flare.common.PagingState
import dev.dimension.flare.common.contextFooterState
import dev.dimension.flare.common.hasPendingRefresh
import dev.dimension.flare.common.initialErrorOrNull
import dev.dimension.flare.common.isResolvedEmpty
import dev.dimension.flare.ui.model.UiTimelineV2
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal interface TimelinePagingController {
    val rawItems: PagingItems<TimelineRecord>
    val autoAdvanceStopped: Boolean

    suspend fun refreshSuspend()

    fun retry()

    fun onItemAccessed(item: UiTimelineV2)
}

internal class AutoAdvanceTracker {
    private var pending: PendingAdvance? = null
    private var stoppedKey: SnapshotKey? = null

    fun nextPrefetchIndex(
        snapshot: ProcessedTimelineSnapshot,
        restorationBlocking: Boolean,
    ): Int? {
        sync(snapshot)
        if (restorationBlocking) return null
        val rawItems = snapshot.rawSnapshotRef
        if (snapshot.entries.isNotEmpty() || rawItems.isEmpty()) return null
        val key = SnapshotKey(snapshot.sourceGeneration, rawItems.size)
        if (stoppedKey == key) return null
        val state = snapshot.toPagingSnapshot()
        if (state.hasPendingRefresh() || state.initialErrorOrNull() != null) return null
        if (state.isAppendLoading()) return null
        if (!state.canAutoAdvanceAppend()) return null
        if (pending?.matches(key) != true) {
            pending = PendingAdvance(key.sourceGeneration, key.rawSize)
        }
        return rawItems.lastIndex
    }

    fun isNoGrowthStopped(snapshot: ProcessedTimelineSnapshot): Boolean {
        sync(snapshot)
        val rawItems = snapshot.rawSnapshotRef
        if (snapshot.entries.isNotEmpty() || rawItems.isEmpty()) return false
        if (snapshot.toPagingSnapshot().isAppendLoading()) return false
        return stoppedKey == SnapshotKey(snapshot.sourceGeneration, rawItems.size)
    }

    fun reset() {
        pending = null
        stoppedKey = null
    }

    private fun sync(snapshot: ProcessedTimelineSnapshot) {
        val rawItems = snapshot.rawSnapshotRef
        val key = SnapshotKey(snapshot.sourceGeneration, rawItems.size)
        val state = snapshot.toPagingSnapshot()
        if (state.hasPendingRefresh() || snapshot.entries.isNotEmpty() || rawItems.isEmpty()) {
            reset()
            return
        }
        if (stoppedKey != null && stoppedKey != key) {
            stoppedKey = null
        }
        val currentPending = pending
        if (currentPending != null && !currentPending.matches(key)) {
            pending = null
            return
        }
        if (state.initialErrorOrNull() != null) {
            pending = null
            return
        }
        if (currentPending == null) return
        val sourceAppend = state.source.append
        val mediatorAppend = state.mediator?.append
        val sourceIsLoading = sourceAppend is LoadState.Loading
        val mediatorIsLoading = mediatorAppend is LoadState.Loading
        val sourceHasMore = sourceAppend is LoadState.NotLoading && !sourceAppend.endOfPaginationReached
        val mediatorHasMore = mediatorAppend is LoadState.NotLoading && !mediatorAppend.endOfPaginationReached
        if (sourceIsLoading || mediatorIsLoading) {
            stoppedKey = null
            pending =
                currentPending.copy(
                    sourceSawLoading = sourceIsLoading || (currentPending.sourceSawLoading && sourceHasMore),
                    mediatorSawLoading = mediatorIsLoading || (currentPending.mediatorSawLoading && mediatorHasMore),
                )
            return
        }
        if (state.isAppendLoading()) {
            return
        }
        val sourceStalled = currentPending.sourceSawLoading && sourceHasMore
        val mediatorStalled = currentPending.mediatorSawLoading && mediatorHasMore
        if (sourceStalled || mediatorStalled) {
            stoppedKey = key
            pending = null
        } else if (!sourceHasMore && !mediatorHasMore) {
            pending = null
        } else if (currentPending.sourceSawLoading || currentPending.mediatorSawLoading) {
            pending = currentPending.copy(sourceSawLoading = false, mediatorSawLoading = false)
        }
    }

    private fun PagingSnapshot.isAppendLoading(): Boolean =
        append is LoadState.Loading || source.append is LoadState.Loading || mediator?.append is LoadState.Loading

    private fun PagingSnapshot.canAutoAdvanceAppend(): Boolean {
        val sourceHasMore = source.append is LoadState.NotLoading && !source.append.endOfPaginationReached
        val mediatorHasMore = mediator?.append?.let { it is LoadState.NotLoading && !it.endOfPaginationReached } == true
        return sourceHasMore || mediatorHasMore
    }

    private data class SnapshotKey(
        val sourceGeneration: Long,
        val rawSize: Int,
    )

    private data class PendingAdvance(
        val sourceGeneration: Long,
        val rawSize: Int,
        val sourceSawLoading: Boolean = false,
        val mediatorSawLoading: Boolean = false,
    ) {
        fun matches(key: SnapshotKey): Boolean = sourceGeneration == key.sourceGeneration && rawSize == key.rawSize
    }
}

internal fun ProcessedTimelineSnapshot.toPagingState(
    rawItems: PagingItems<TimelineRecord>,
    prefetchDistance: Int,
    autoAdvanceStopped: Boolean,
    onRefreshSuspend: suspend () -> Unit,
    onRetry: () -> Unit,
    onItemAccessed: (UiTimelineV2) -> Unit,
): PagingState<UiTimelineV2> {
    val snapshot = toPagingSnapshot()
    if (entries.isNotEmpty()) {
        val presentedEntries = entries
        val capturedRawSnapshot = rawSnapshotRef
        return PagingState.Success.SnapshotSuccess(
            items = presentedEntries.map { it.item }.toImmutableList(),
            snapshotIdentity = capturedRawSnapshot,
            isCurrentSnapshot = { capturedRawSnapshot === rawItems.itemSnapshotList },
            onAccess = { index, item ->
                val entry = presentedEntries.getOrNull(index) ?: return@SnapshotSuccess
                if (entry.rawIndex !in capturedRawSnapshot.indices) return@SnapshotSuccess
                val record = rawItems[entry.rawIndex]
                val nearPresentedTail = prefetchDistance >= 0 && index >= presentedEntries.lastIndex - prefetchDistance
                val prefetchIndex =
                    if (nearPresentedTail) {
                        maxOf(entry.maxCoveredRawIndex, capturedRawSnapshot.lastIndex).coerceAtMost(capturedRawSnapshot.lastIndex)
                    } else {
                        entry.maxCoveredRawIndex.coerceAtMost(capturedRawSnapshot.lastIndex)
                    }
                if (prefetchIndex > entry.rawIndex) {
                    rawItems.prefetch(prefetchIndex)
                }
                if (record != null) {
                    onItemAccessed(item)
                }
            },
            onRefresh = onRefreshSuspend,
            onRetry = onRetry,
            isRefreshing = snapshot.refresh is LoadState.Loading,
            appendState = contextLoadStates?.contextFooterState() ?: loadState.append,
            sourceAppendState = snapshot.source.append,
        )
    }
    val initialError = snapshot.initialErrorOrNull()
    if (initialError != null) {
        return PagingState.Error(
            error = initialError,
            onRetry = onRetry,
        )
    }
    if (!snapshot.isResolvedEmpty() && !autoAdvanceStopped) {
        return PagingState.Loading()
    }
    return PagingState.Empty(rawItems::refresh)
}

internal fun ProcessedTimelineSnapshot.resolveRawAnchorIndex(presentedIndex: Int?): Int? {
    if (presentedIndex == null) return null
    return entries.getOrNull(presentedIndex)?.rawIndex
}

internal suspend fun awaitProcessedRefresh(
    rawItems: PagingItems<TimelineRecord>,
    processedSnapshots: StateFlow<ProcessedTimelineSnapshot?>,
) {
    rawItems.refreshSuspend()
    val (refreshedSnapshot, refreshedLoadState) =
        withContext(Dispatchers.Main.immediate) {
            rawItems.itemSnapshotList to rawItems.loadState
        }
    processedSnapshots.first { processed ->
        if (processed == null) return@first false
        val (latestSnapshot, latestLoadState) =
            withContext(Dispatchers.Main.immediate) {
                rawItems.itemSnapshotList to rawItems.loadState
            }
        (processed.rawSnapshotRef === refreshedSnapshot && processed.loadState == refreshedLoadState) ||
            (processed.rawSnapshotRef === latestSnapshot && processed.loadState == latestLoadState)
    }
}

private fun ProcessedTimelineSnapshot.toPagingSnapshot(): PagingSnapshot =
    PagingSnapshot(
        itemCount = entries.size,
        refresh = loadState.refresh,
        prepend = loadState.prepend,
        append = loadState.append,
        source = loadState.source,
        mediator = loadState.mediator,
    )
