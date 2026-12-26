package dev.dimension.flare.ui.presenter.pipeline

import androidx.paging.LoadState
import dev.dimension.flare.data.database.cache.model.TranslationDisplayOptions
import dev.dimension.flare.data.plugin.TimelineProcessorService
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.presenter.attachPluginWidgets
import dev.dimension.flare.ui.presenter.home.TimelineVisibility
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

internal fun interface AnchorGuard {
    fun isAnchored(item: UiTimelineV2): Boolean

    companion object {
        val None: AnchorGuard = AnchorGuard { false }
    }
}

internal sealed interface TimelineStage

internal interface TimelineItemStage<Input : Any> : TimelineStage {
    val inputFlow: Flow<Input>
    val memoizePerItem: Boolean
        get() = true

    fun inputKey(
        item: UiTimelineV2,
        input: Input,
    ): Any? = input

    suspend fun apply(
        item: UiTimelineV2,
        input: Input,
    ): UiTimelineV2
}

internal interface TimelineFilterStage<Input : Any> : TimelineStage {
    val inputFlow: Flow<Input>
    val respectsAnchorGuard: Boolean
        get() = true

    suspend fun isVisible(
        item: UiTimelineV2,
        input: Input,
    ): Boolean
}

internal interface TimelineWindowStage<Input : Any> : TimelineStage {
    val inputFlow: Flow<Input>

    suspend fun transform(
        items: List<IndexedTimelineItem>,
        input: Input,
    ): List<IndexedTimelineItem>
}

internal class TranslationMaterializeStage(
    val inputFlow: Flow<TranslationDisplayOptions>,
) {
    fun materialize(
        record: TimelineRecord,
        options: TranslationDisplayOptions,
    ): UiTimelineV2 =
        when (record) {
            is TimelineRecord.Cached -> record.pageItem.toUi(options)
            is TimelineRecord.Raw -> record.item
        }
}

internal class GapInteractionStage(
    override val inputFlow: Flow<Map<String, LoadState>>,
    private val onActivateGap: (UiTimelineV2.Gap, (List<String>) -> Unit) -> Unit,
) : TimelineItemStage<Map<String, LoadState>> {
    override fun inputKey(
        item: UiTimelineV2,
        input: Map<String, LoadState>,
    ): Any? =
        if (item !is UiTimelineV2.Gap) {
            Unit
        } else {
            input[item.stableItemKey]
        }

    override suspend fun apply(
        item: UiTimelineV2,
        input: Map<String, LoadState>,
    ): UiTimelineV2 {
        if (item !is UiTimelineV2.Gap) return item
        val state = input[item.stableItemKey]
        return item.copy(
            loading = state is LoadState.Loading,
            failed = state is LoadState.Error,
            onActivate = { onInserted -> onActivateGap(item, onInserted) },
        )
    }
}

internal class VisibilityFilterStage(
    override val inputFlow: Flow<TimelineVisibility>,
) : TimelineFilterStage<TimelineVisibility> {
    override val respectsAnchorGuard: Boolean = true

    override suspend fun isVisible(
        item: UiTimelineV2,
        input: TimelineVisibility,
    ): Boolean = input.isVisible(item)
}

internal class GapPolicyFilterStage(
    override val inputFlow: Flow<Boolean>,
) : TimelineFilterStage<Boolean> {
    override val respectsAnchorGuard: Boolean = false

    override suspend fun isVisible(
        item: UiTimelineV2,
        input: Boolean,
    ): Boolean = input || item !is UiTimelineV2.Gap
}

internal class CustomItemTransformStage(
    private val transform: suspend (UiTimelineV2) -> UiTimelineV2,
) : TimelineItemStage<Unit> {
    override val inputFlow: Flow<Unit> = flowOf(Unit)

    override suspend fun apply(
        item: UiTimelineV2,
        input: Unit,
    ): UiTimelineV2 = if (item is UiTimelineV2.Gap) item else transform(item)
}

internal class PluginWidgetOverlayStage(
    private val service: TimelineProcessorService?,
) : TimelineItemStage<Long> {
    override val inputFlow: Flow<Long> = service?.overlayRevision ?: flowOf(0L)

    override suspend fun apply(
        item: UiTimelineV2,
        input: Long,
    ): UiTimelineV2 = service?.let { item.attachPluginWidgets(it) } ?: item
}
