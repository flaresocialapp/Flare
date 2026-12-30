package dev.dimension.flare.ui.presenter.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.paging.LoadState
import dev.dimension.flare.common.PagingSnapshot
import dev.dimension.flare.common.PagingState
import dev.dimension.flare.common.contextFooterState
import dev.dimension.flare.common.initialErrorOrNull
import dev.dimension.flare.common.isResolvedEmpty
import dev.dimension.flare.common.refreshSuspend
import dev.dimension.flare.data.datasource.microblog.pagingConfig
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.ui.model.UiMedia
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.contentPostOrNull
import dev.dimension.flare.ui.presenter.PresenterBase
import dev.dimension.flare.ui.presenter.home.TimelinePresenter
import dev.dimension.flare.ui.presenter.pipeline.AutoAdvanceTracker
import dev.dimension.flare.ui.presenter.pipeline.PresentedEntry
import dev.dimension.flare.ui.presenter.pipeline.ProcessedTimelineSnapshot
import dev.dimension.flare.ui.presenter.pipeline.TimelinePagingController
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

public class ProfileMediaPresenter(
    private val mediaTimelinePresenter: TimelinePresenter,
    private val showAllImages: Boolean,
) : PresenterBase<ProfileMediaState>() {
    @Composable
    override fun body(): ProfileMediaState {
        val (snapshot, controller) = mediaTimelinePresenter.collectProcessedSnapshot()
        val mediaEntries =
            remember(snapshot, showAllImages) {
                projectProfileMedia(snapshot, showAllImages)
            }
        val mediaAutoAdvanceTracker = remember(mediaTimelinePresenter, showAllImages) { AutoAdvanceTracker() }
        val emptyMediaSnapshot =
            remember(snapshot, mediaEntries) {
                if (mediaEntries.isEmpty()) snapshot.copy(entries = persistentListOf()) else null
            }
        LaunchedEffect(emptyMediaSnapshot) {
            emptyMediaSnapshot?.let { empty ->
                mediaAutoAdvanceTracker.nextPrefetchIndex(empty, restorationBlocking = false)?.let { prefetchIndex ->
                    controller.rawItems.prefetch(prefetchIndex)
                }
            }
        }
        val autoAdvanceStopped =
            controller.autoAdvanceStopped ||
                (emptyMediaSnapshot != null && mediaAutoAdvanceTracker.isNoGrowthStopped(emptyMediaSnapshot))
        val onRefreshSuspend =
            remember(controller, mediaAutoAdvanceTracker) {
                suspend {
                    mediaAutoAdvanceTracker.reset()
                    controller.refreshSuspend()
                }
            }
        val state =
            snapshot.toProfileMediaPagingState(
                mediaEntries = mediaEntries,
                controller = controller,
                prefetchDistance = pagingConfig.prefetchDistance,
                autoAdvanceStopped = autoAdvanceStopped,
                onRefreshSuspend = onRefreshSuspend,
            )
        return object : ProfileMediaState {
            override val mediaState = state

            override suspend fun refreshSuspend() {
                mediaState.refreshSuspend()
            }
        }
    }

    public fun getMediaTimelinePresenter(): TimelinePresenter = mediaTimelinePresenter
}

private fun projectProfileMedia(
    snapshot: ProcessedTimelineSnapshot,
    showAllImages: Boolean,
): List<Pair<ProfileMedia, PresentedEntry>> {
    if (snapshot.entries.isEmpty()) return emptyList()
    val result = ArrayList<Pair<ProfileMedia, PresentedEntry>>()
    for (entry in snapshot.entries) {
        val post = entry.item.contentPostOrNull() ?: continue
        if (showAllImages) {
            post.images.forEachIndexed { index, media ->
                result.add(ProfileMedia(media, post, post.statusKey, index) to entry)
            }
        } else {
            post.images.firstOrNull()?.let { media ->
                result.add(ProfileMedia(media, post, post.statusKey, 0) to entry)
            }
        }
    }
    return result
}

private fun ProcessedTimelineSnapshot.toProfileMediaPagingState(
    mediaEntries: List<Pair<ProfileMedia, PresentedEntry>>,
    controller: TimelinePagingController,
    prefetchDistance: Int,
    autoAdvanceStopped: Boolean,
    onRefreshSuspend: suspend () -> Unit,
): PagingState<ProfileMedia> {
    val rawItems = controller.rawItems
    val pagingSnapshot =
        PagingSnapshot(
            itemCount = mediaEntries.size,
            refresh = loadState.refresh,
            prepend = loadState.prepend,
            append = loadState.append,
            source = loadState.source,
            mediator = loadState.mediator,
        )
    if (mediaEntries.isNotEmpty()) {
        val capturedRawSnapshot = rawSnapshotRef
        return PagingState.Success.SnapshotSuccess(
            items = mediaEntries.map { it.first }.toImmutableList(),
            snapshotIdentity = capturedRawSnapshot,
            isCurrentSnapshot = { capturedRawSnapshot === rawItems.itemSnapshotList },
            onAccess = { index, _ ->
                val (_, entry) = mediaEntries.getOrNull(index) ?: return@SnapshotSuccess
                if (entry.rawIndex !in capturedRawSnapshot.indices) return@SnapshotSuccess
                val record = rawItems[entry.rawIndex]
                val nearPresentedTail = prefetchDistance >= 0 && index >= mediaEntries.lastIndex - prefetchDistance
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
                    controller.onItemAccessed(entry.item)
                }
            },
            onRefresh = onRefreshSuspend,
            onRetry = controller::retry,
            isRefreshing = pagingSnapshot.refresh is LoadState.Loading,
            appendState = contextLoadStates?.contextFooterState() ?: loadState.append,
            sourceAppendState = pagingSnapshot.source.append,
        )
    }
    val initialError = pagingSnapshot.initialErrorOrNull()
    if (initialError != null) {
        return PagingState.Error(
            error = initialError,
            onRetry = controller::retry,
        )
    }
    if (!pagingSnapshot.isResolvedEmpty() && !autoAdvanceStopped) {
        return PagingState.Loading()
    }
    return PagingState.Empty(rawItems::refresh)
}

@Immutable
public interface ProfileMediaState {
    public val mediaState: PagingState<ProfileMedia>

    public suspend fun refreshSuspend()
}

@Immutable
public data class ProfileMedia internal constructor(
    val media: UiMedia,
    val status: UiTimelineV2,
    val statusKey: MicroBlogKey,
    val index: Int,
) {
    val key: String = "$statusKey-$index"
}
