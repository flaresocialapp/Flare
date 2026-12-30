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

internal data class GapInteractionState(
    val activity: Map<String, LoadState> = emptyMap(),
    val activationToken: Any? = null,
)

internal class GapInteractionStage(
    override val inputFlow: Flow<GapInteractionState>,
    private val onActivateGap: (gap: UiTimelineV2.Gap, activationToken: Any?, onInserted: (List<String>) -> Unit) -> Unit,
) : TimelineItemStage<GapInteractionState> {
    override fun inputKey(
        item: UiTimelineV2,
        input: GapInteractionState,
    ): Any? =
        if (item !is UiTimelineV2.Gap) {
            Unit
        } else {
            GapMemoKey(
                state = input.activity[item.stableItemKey],
                activationToken = input.activationToken,
            )
        }

    override suspend fun apply(
        item: UiTimelineV2,
        input: GapInteractionState,
    ): UiTimelineV2 {
        if (item !is UiTimelineV2.Gap) return item
        val state = input.activity[item.stableItemKey]
        val token = input.activationToken
        return item.copy(
            loading = state is LoadState.Loading,
            failed = state is LoadState.Error,
            onActivate = { onInserted -> onActivateGap(item, token, onInserted) },
        )
    }

    private class GapMemoKey(
        val state: LoadState?,
        val activationToken: Any?,
    ) {
        override fun equals(other: Any?): Boolean = other is GapMemoKey && state == other.state && activationToken === other.activationToken

        override fun hashCode(): Int = 31 * (state?.hashCode() ?: 0) + (activationToken?.hashCode() ?: 0)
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
