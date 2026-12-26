package dev.dimension.flare.ui.presenter.pipeline

import androidx.paging.CombinedLoadStates
import androidx.paging.ItemSnapshotList
import androidx.paging.LoadStates
import dev.dimension.flare.data.datasource.microblog.paging.TimelinePageItem
import dev.dimension.flare.ui.model.UiTimelineV2
import kotlinx.collections.immutable.ImmutableList

internal sealed interface TimelineRecord {
    val stableKey: String
    val cacheToken: Any

    data class Cached(
        val pageItem: TimelinePageItem,
    ) : TimelineRecord {
        override val stableKey: String
            get() = pageItem.baseItem.stableItemKey

        override val cacheToken: Any
            get() = pageItem.identity
    }

    data class Raw(
        val item: UiTimelineV2,
    ) : TimelineRecord {
        override val stableKey: String
            get() = item.stableItemKey

        override val cacheToken: Any
            get() = item
    }
}

internal data class IndexedTimelineItem(
    val item: UiTimelineV2,
    val rawIndex: Int,
    val maxCoveredRawIndex: Int = rawIndex,
    val recordToken: Any,
)

internal data class PresentedEntry(
    val item: UiTimelineV2,
    val rawIndex: Int,
    val maxCoveredRawIndex: Int,
)

internal data class RawPagingSnapshot(
    val sourceGeneration: Long,
    val items: ItemSnapshotList<TimelineRecord>,
    val loadState: CombinedLoadStates,
    val contextLoadStates: LoadStates? = null,
)

internal data class ProcessedTimelineSnapshot(
    val sourceGeneration: Long,
    val entries: ImmutableList<PresentedEntry>,
    val rawSnapshotRef: ItemSnapshotList<TimelineRecord>,
    val loadState: CombinedLoadStates,
    val contextLoadStates: LoadStates? = null,
)
