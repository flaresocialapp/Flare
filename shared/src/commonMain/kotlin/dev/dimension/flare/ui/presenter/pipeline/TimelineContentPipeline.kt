@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.dimension.flare.ui.presenter.pipeline

import androidx.paging.LoadState
import dev.dimension.flare.data.database.cache.model.TranslationDisplayOptions
import dev.dimension.flare.data.datastore.AppDataStore
import dev.dimension.flare.data.model.tab.TimelineFilterConfig
import dev.dimension.flare.data.plugin.TimelineProcessorService
import dev.dimension.flare.data.plugin.timelineProcessorServiceOrNull
import dev.dimension.flare.data.repository.LocalFilterRepository
import dev.dimension.flare.data.repository.MxgaRepository
import dev.dimension.flare.data.repository.SettingsRepository
import dev.dimension.flare.data.translation.PreTranslationService
import dev.dimension.flare.data.translation.TranslationSettingsSupport
import dev.dimension.flare.model.PlatformRegistry
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.withPluginWidgets
import dev.dimension.flare.ui.presenter.home.TimelineVisibility
import dev.dimension.flare.ui.presenter.home.observeTimelineFilterConfig
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Provided
import org.koin.core.annotation.Single
import kotlin.concurrent.atomics.AtomicReference

internal data class TimelinePipelineProfile(
    val includeTranslationMaterialize: Boolean = true,
    val includeGapInteraction: Boolean = false,
    val includeVisibilityFilters: Boolean = true,
    val includeWindowStages: Boolean = true,
    val includeCustomItemTransform: Boolean = true,
    val includePluginWidgets: Boolean = true,
    val includeAccessObserver: Boolean = true,
    val allowLongTextTranslation: Boolean = false,
) {
    companion object {
        val DefaultTimeline: TimelinePipelineProfile = TimelinePipelineProfile()

        val DetailList: TimelinePipelineProfile =
            TimelinePipelineProfile(
                includeTranslationMaterialize = true,
                includeGapInteraction = false,
                includeVisibilityFilters = false,
                includeWindowStages = false,
                includeCustomItemTransform = false,
                includePluginWidgets = false,
                includeAccessObserver = false,
                allowLongTextTranslation = true,
            )

        val PluginOverlayOnly: TimelinePipelineProfile =
            TimelinePipelineProfile(
                includeTranslationMaterialize = false,
                includeGapInteraction = false,
                includeVisibilityFilters = false,
                includeWindowStages = false,
                includeCustomItemTransform = false,
                includePluginWidgets = true,
                includeAccessObserver = false,
                allowLongTextTranslation = false,
            )
    }
}

internal class ObservedTimelineItems(
    val source: List<UiTimelineV2>,
    val items: ImmutableList<UiTimelineV2>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ObservedTimelineItems) return false
        return source === other.source && items == other.items
    }

    override fun hashCode(): Int {
        // Exclude source so equals/hashCode holds for reference-identity tokens without O(N) list hashing.
        return items.hashCode()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class TimelineContentPipeline(
    val enricherHub: TimelineEnricherHub,
    private val translationStage: TranslationMaterializeStage? = null,
    private val baseOverlayStages: List<TimelineItemStage<*>> = emptyList(),
    private val filterStages: List<TimelineFilterStage<*>> = emptyList(),
    private val windowStages: List<TimelineWindowStage<*>> = emptyList(),
    private val itemTransformStages: List<TimelineItemStage<*>> = emptyList(),
    private val overlayStages: List<TimelineItemStage<*>> = emptyList(),
    private val anchorGuard: AnchorGuard = AnchorGuard.None,
) {
    fun process(
        rawSnapshots: Flow<RawPagingSnapshot>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): Flow<ProcessedTimelineSnapshot> {
        val memoRef = AtomicReference(PipelineMemoState())
        return combineInputs(
            sourceFlow = rawSnapshots,
            includeTranslation = true,
        ).conflate()
            .mapLatest { inputs ->
                val snapshot = inputs.source
                if (snapshot.items.isEmpty()) {
                    currentCoroutineContext().ensureActive()
                    memoRef.store(PipelineMemoState())
                    enricherHub.onVisibleItems(snapshot.sourceGeneration, inputs.submissionRevision, emptyList())
                    return@mapLatest ProcessedTimelineSnapshot(
                        sourceGeneration = snapshot.sourceGeneration,
                        entries = persistentListOf(),
                        rawSnapshotRef = snapshot.items,
                        loadState = snapshot.loadState,
                        contextLoadStates = snapshot.contextLoadStates,
                    )
                }
                withContext(dispatcher) {
                    val prevMemo = memoRef.load()
                    val (entries, nextMemo) = executeSnapshot(snapshot, inputs, prevMemo)
                    currentCoroutineContext().ensureActive()
                    memoRef.store(nextMemo)
                    ProcessedTimelineSnapshot(
                        sourceGeneration = snapshot.sourceGeneration,
                        entries = entries,
                        rawSnapshotRef = snapshot.items,
                        loadState = snapshot.loadState,
                        contextLoadStates = snapshot.contextLoadStates,
                    )
                }
            }
    }

    fun observeItems(
        items: Flow<List<UiTimelineV2>>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): Flow<ImmutableList<UiTimelineV2>> = observeItemsWithSource(items = items, dispatcher = dispatcher).map { it.items }

    fun observeItemsWithSource(
        items: Flow<List<UiTimelineV2>>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): Flow<ObservedTimelineItems> {
        val memoRef = AtomicReference(PipelineMemoState())
        val previousOutputRef = AtomicReference<ImmutableList<UiTimelineV2>>(persistentListOf())
        return combineInputs(
            sourceFlow = items,
            includeTranslation = false,
        ).conflate()
            .mapLatest { inputs ->
                val rawItems = inputs.source
                if (rawItems.isEmpty()) {
                    currentCoroutineContext().ensureActive()
                    memoRef.store(PipelineMemoState())
                    previousOutputRef.store(persistentListOf())
                    enricherHub.onVisibleItems(0L, inputs.submissionRevision, emptyList())
                    return@mapLatest ObservedTimelineItems(rawItems, persistentListOf())
                }
                withContext(dispatcher) {
                    val context = currentCoroutineContext()
                    val indexed =
                        ArrayList<IndexedTimelineItem>(rawItems.size).apply {
                            rawItems.forEachIndexed { index, item ->
                                context.ensureActive()
                                add(
                                    IndexedTimelineItem(
                                        item = item,
                                        rawIndex = index,
                                        maxCoveredRawIndex = index,
                                        recordToken = item,
                                    ),
                                )
                            }
                        }
                    val prevMemo = memoRef.load()
                    val (processed, nextMemo) =
                        executeStages(
                            initial = indexed,
                            sourceGeneration = 0L,
                            inputs = inputs,
                            prevMemo = prevMemo,
                        )
                    context.ensureActive()
                    memoRef.store(nextMemo)
                    val previousOutput = previousOutputRef.load()
                    val result =
                        if (
                            previousOutput.size == processed.size &&
                            processed.indices.all { index -> processed[index].item === previousOutput[index] }
                        ) {
                            previousOutput
                        } else {
                            processed.map { it.item }.toImmutableList()
                        }
                    context.ensureActive()
                    previousOutputRef.store(result)
                    ObservedTimelineItems(rawItems, result)
                }
            }
    }

    private suspend fun executeSnapshot(
        snapshot: RawPagingSnapshot,
        inputs: PipelineInputs<RawPagingSnapshot>,
        prevMemo: PipelineMemoState,
    ): Pair<ImmutableList<PresentedEntry>, PipelineMemoState> {
        val context = currentCoroutineContext()
        val rawItems = snapshot.items
        val rawCount = rawItems.size
        val indexed = ArrayList<IndexedTimelineItem>(rawCount)
        val options = inputs.translationOptions
        for (rawIndex in 0 until rawCount) {
            context.ensureActive()
            val record = rawItems[rawIndex] ?: continue
            val materialized =
                if (translationStage != null && options != null) {
                    translationStage.materialize(record, options)
                } else {
                    when (record) {
                        is TimelineRecord.Cached -> record.pageItem.baseItem
                        is TimelineRecord.Raw -> record.item
                    }
                }
            indexed.add(
                IndexedTimelineItem(
                    item = materialized,
                    rawIndex = rawIndex,
                    maxCoveredRawIndex = rawIndex,
                    recordToken = record.cacheToken,
                ),
            )
        }
        val (processed, nextMemo) =
            executeStages(
                initial = indexed,
                sourceGeneration = snapshot.sourceGeneration,
                inputs = inputs,
                prevMemo = prevMemo,
            )
        context.ensureActive()
        return finalizePresentedEntries(processed, rawCount) to nextMemo
    }

    private suspend fun executeStages(
        initial: List<IndexedTimelineItem>,
        sourceGeneration: Long,
        inputs: PipelineInputs<*>,
        prevMemo: PipelineMemoState,
    ): Pair<List<IndexedTimelineItem>, PipelineMemoState> {
        var current = initial
        val nextBaseMemos =
            runItemStages(
                stages = baseOverlayStages,
                stageInputs = inputs.baseOverlayInputs,
                prevMemos = prevMemo.baseOverlayMemos,
                items = current,
            ).also { current = it.first }.second

        current = applyFilters(current, inputs.filterInputs)
        current = applyWindowStages(current, inputs.windowInputs)

        val nextTransformMemos =
            runItemStages(
                stages = itemTransformStages,
                stageInputs = inputs.itemTransformInputs,
                prevMemos = prevMemo.itemTransformMemos,
                items = current,
            ).also { current = it.first }.second

        val visibleItems = current.map { it.item }
        val submissionCandidates = stripPluginWidgetsIfNeeded(visibleItems)
        currentCoroutineContext().ensureActive()
        enricherHub.onVisibleItems(
            sourceGeneration = sourceGeneration,
            revision = inputs.submissionRevision,
            items = submissionCandidates,
        )

        val nextOverlayMemos =
            runItemStages(
                stages = overlayStages,
                stageInputs = inputs.overlayInputs,
                prevMemos = prevMemo.overlayMemos,
                items = current,
            ).also { current = it.first }.second

        return current to
            PipelineMemoState(
                baseOverlayMemos = nextBaseMemos,
                itemTransformMemos = nextTransformMemos,
                overlayMemos = nextOverlayMemos,
            )
    }

    private suspend fun runItemStages(
        stages: List<TimelineItemStage<*>>,
        stageInputs: List<Any>,
        prevMemos: List<Map<Any, MemoizedItem>>,
        items: List<IndexedTimelineItem>,
    ): Pair<List<IndexedTimelineItem>, List<Map<Any, MemoizedItem>>> {
        if (stages.isEmpty() || items.isEmpty()) {
            return items to if (stages.isEmpty()) emptyList() else List(stages.size) { emptyMap() }
        }
        var current = items
        val context = currentCoroutineContext()
        val nextMemos = ArrayList<Map<Any, MemoizedItem>>(stages.size)
        for (stageIndex in stages.indices) {
            context.ensureActive()
            val stage = stages[stageIndex]
            val stageInput = stageInputs[stageIndex]
            val prevStageMemo = prevMemos.getOrNull(stageIndex) ?: emptyMap()
            val (updated, nextStageMemo) = applyItemStage(stage, stageInput, prevStageMemo, current)
            current = updated
            nextMemos.add(nextStageMemo)
        }
        return current to nextMemos
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun applyItemStage(
        stage: TimelineItemStage<*>,
        stageInput: Any,
        prevStageMemo: Map<Any, MemoizedItem>,
        items: List<IndexedTimelineItem>,
    ): Pair<List<IndexedTimelineItem>, Map<Any, MemoizedItem>> {
        val typedStage = stage as TimelineItemStage<Any>
        val context = currentCoroutineContext()
        if (!typedStage.memoizePerItem) {
            val mapped =
                items.map { entry ->
                    context.ensureActive()
                    val next = typedStage.apply(entry.item, stageInput)
                    if (next === entry.item) entry else entry.copy(item = next)
                }
            return mapped to emptyMap()
        }
        val nextMemo = HashMap<Any, MemoizedItem>(items.size)
        var changed = false
        val mapped =
            ArrayList<IndexedTimelineItem>(items.size).apply {
                for (entry in items) {
                    context.ensureActive()
                    val token = entry.recordToken
                    val inputItem = entry.item
                    val key = typedStage.inputKey(inputItem, stageInput)
                    val prev = prevStageMemo[token]
                    val outputItem =
                        if (prev != null && prev.input === inputItem && prev.inputKey == key) {
                            prev.output
                        } else {
                            val candidate = typedStage.apply(inputItem, stageInput)
                            if (prev != null && prev.input === inputItem && (candidate === prev.output || candidate == prev.output)) {
                                prev.output
                            } else {
                                candidate
                            }
                        }
                    nextMemo[token] = MemoizedItem(input = inputItem, inputKey = key, output = outputItem)
                    if (outputItem !== inputItem) {
                        changed = true
                        add(entry.copy(item = outputItem))
                    } else {
                        add(entry)
                    }
                }
            }
        return (if (changed) mapped else items) to nextMemo
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun applyFilters(
        items: List<IndexedTimelineItem>,
        filterInputs: List<Any>,
    ): List<IndexedTimelineItem> {
        if (filterStages.isEmpty() || items.isEmpty()) {
            return items
        }
        var current = items
        val context = currentCoroutineContext()
        for (stageIndex in filterStages.indices) {
            context.ensureActive()
            val stage = filterStages[stageIndex] as TimelineFilterStage<Any>
            val input = filterInputs[stageIndex]
            current =
                current.filter { entry ->
                    context.ensureActive()
                    (stage.respectsAnchorGuard && anchorGuard.isAnchored(entry.item)) ||
                        stage.isVisible(entry.item, input)
                }
            if (current.isEmpty()) {
                return current
            }
        }
        return current
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun applyWindowStages(
        items: List<IndexedTimelineItem>,
        windowInputs: List<Any>,
    ): List<IndexedTimelineItem> {
        if (windowStages.isEmpty() || items.isEmpty()) {
            return items
        }
        var current = items
        val context = currentCoroutineContext()
        for (stageIndex in windowStages.indices) {
            context.ensureActive()
            val stage = windowStages[stageIndex] as TimelineWindowStage<Any>
            current = stage.transform(current, windowInputs[stageIndex])
            if (current.isEmpty()) {
                return current
            }
        }
        return current
    }

    private fun <T> combineInputs(
        sourceFlow: Flow<T>,
        includeTranslation: Boolean,
    ): Flow<PipelineInputs<T>> {
        val flows = ArrayList<Flow<Any?>>()
        flows.add(sourceFlow)
        flows.add(enricherHub.submissionRevision)
        val hasTranslation = includeTranslation && translationStage != null
        if (hasTranslation) {
            flows.add(translationStage.inputFlow)
        }
        baseOverlayStages.forEach { flows.add(it.inputFlow) }
        filterStages.forEach { flows.add(it.inputFlow) }
        windowStages.forEach { flows.add(it.inputFlow) }
        itemTransformStages.forEach { flows.add(it.inputFlow) }
        overlayStages.forEach { flows.add(it.inputFlow) }
        return combine(flows) { values ->
            var cursor = 0

            @Suppress("UNCHECKED_CAST")
            val source = values[cursor++] as T
            val submissionRevision = values[cursor++] as Long
            val translationOptions =
                if (hasTranslation) {
                    values[cursor++] as TranslationDisplayOptions
                } else {
                    null
                }
            val baseOverlayInputs = sliceInputs(values, cursor, baseOverlayStages.size).also { cursor += baseOverlayStages.size }
            val filterInputs = sliceInputs(values, cursor, filterStages.size).also { cursor += filterStages.size }
            val windowInputs = sliceInputs(values, cursor, windowStages.size).also { cursor += windowStages.size }
            val itemTransformInputs = sliceInputs(values, cursor, itemTransformStages.size).also { cursor += itemTransformStages.size }
            val overlayInputs = sliceInputs(values, cursor, overlayStages.size)
            PipelineInputs(
                source = source,
                submissionRevision = submissionRevision,
                translationOptions = translationOptions,
                baseOverlayInputs = baseOverlayInputs,
                filterInputs = filterInputs,
                windowInputs = windowInputs,
                itemTransformInputs = itemTransformInputs,
                overlayInputs = overlayInputs,
            )
        }
    }

    private fun sliceInputs(
        values: Array<Any?>,
        start: Int,
        count: Int,
    ): List<Any> {
        if (count == 0) return emptyList()
        return ArrayList<Any>(count).apply {
            for (index in 0 until count) {
                add(values[start + index] as Any)
            }
        }
    }

    private data class PipelineInputs<T>(
        val source: T,
        val submissionRevision: Long,
        val translationOptions: TranslationDisplayOptions?,
        val baseOverlayInputs: List<Any>,
        val filterInputs: List<Any>,
        val windowInputs: List<Any>,
        val itemTransformInputs: List<Any>,
        val overlayInputs: List<Any>,
    )

    private data class MemoizedItem(
        val input: UiTimelineV2,
        val inputKey: Any?,
        val output: UiTimelineV2,
    )

    private data class PipelineMemoState(
        val baseOverlayMemos: List<Map<Any, MemoizedItem>> = emptyList(),
        val itemTransformMemos: List<Map<Any, MemoizedItem>> = emptyList(),
        val overlayMemos: List<Map<Any, MemoizedItem>> = emptyList(),
    )
}

private fun finalizePresentedEntries(
    entries: List<IndexedTimelineItem>,
    rawCount: Int,
): ImmutableList<PresentedEntry> {
    if (entries.isEmpty()) {
        return persistentListOf()
    }
    val lastIndex = entries.lastIndex
    val result = ArrayList<PresentedEntry>(entries.size)
    for (i in 0..lastIndex) {
        val entry = entries[i]
        val finalizedMax =
            if (i < lastIndex) {
                maxOf(entry.maxCoveredRawIndex, entries[i + 1].rawIndex - 1)
            } else {
                maxOf(entry.maxCoveredRawIndex, rawCount - 1)
            }
        result.add(
            PresentedEntry(
                item = entry.item,
                rawIndex = entry.rawIndex,
                maxCoveredRawIndex = finalizedMax,
            ),
        )
    }
    return result.toImmutableList()
}

private fun stripPluginWidgetsIfNeeded(items: List<UiTimelineV2>): List<UiTimelineV2> {
    var result: MutableList<UiTimelineV2>? = null
    for (index in items.indices) {
        val original = items[index]
        val stripped = original.withPluginWidgets { persistentListOf() }
        if (stripped !== original) {
            val target =
                result ?: ArrayList<UiTimelineV2>(items.size).apply {
                    for (prefix in 0 until index) {
                        add(items[prefix])
                    }
                    result = this
                }
            target.add(stripped)
        } else {
            result?.add(original)
        }
    }
    return result ?: items
}

@Single
internal class TimelinePipelineFactory(
    private val appDataStore: AppDataStore,
    private val settingsRepository: SettingsRepository,
    private val localFilterRepository: LocalFilterRepository,
    private val mxgaRepository: MxgaRepository,
    @Provided private val platformRegistry: PlatformRegistry,
    private val preTranslationService: PreTranslationService,
) {
    fun create(
        profile: TimelinePipelineProfile = TimelinePipelineProfile.DefaultTimeline,
        timelineTabItemId: String? = null,
        anchorGuard: AnchorGuard = AnchorGuard.None,
        gapActivity: StateFlow<Map<String, LoadState>>? = null,
        gapActivationToken: StateFlow<Any?>? = null,
        gapEnabledFlow: Flow<Boolean> = flowOf(false),
        onActivateGap: ((UiTimelineV2.Gap, Any?, (List<String>) -> Unit) -> Unit)? = null,
        customItemTransform: (suspend (UiTimelineV2) -> UiTimelineV2)? = null,
        extraWindowStages: List<TimelineWindowStage<*>> = emptyList(),
        timelineProcessorService: TimelineProcessorService? = timelineProcessorServiceOrNull(),
        accessObserverEnricher: ItemAccessObserverEnricher? =
            if (profile.includeAccessObserver) ItemAccessObserverEnricher() else null,
    ): TimelineContentPipeline {
        val enrichers =
            buildList {
                if (profile.includeTranslationMaterialize) {
                    add(PreTranslationEnricher(preTranslationService))
                }
                if (profile.includePluginWidgets) {
                    add(PluginWidgetEnricher(timelineProcessorService))
                }
                if (profile.includeAccessObserver && accessObserverEnricher != null) {
                    add(accessObserverEnricher)
                }
            }
        val translationStage =
            if (profile.includeTranslationMaterialize) {
                TranslationMaterializeStage(TranslationSettingsSupport.displayOptionsFlow(appDataStore))
            } else {
                null
            }
        val baseOverlayStages =
            if (profile.includeGapInteraction && gapActivity != null && onActivateGap != null) {
                val gapStateFlow =
                    if (gapActivationToken != null) {
                        combine(gapActivity, gapActivationToken) { activity, token ->
                            GapInteractionState(activity = activity, activationToken = token)
                        }
                    } else {
                        gapActivity.map { activity -> GapInteractionState(activity = activity, activationToken = null) }
                    }
                listOf(GapInteractionStage(gapStateFlow, onActivateGap))
            } else {
                emptyList()
            }
        val filterStages =
            if (profile.includeVisibilityFilters) {
                val visibilityFlow =
                    combine(
                        localFilterRepository.getFlow(forTimeline = true),
                        observeTimelineFilterConfig(settingsRepository, timelineTabItemId),
                        settingsRepository.appSettings.map { it.mxgaEnabled }.distinctUntilChanged(),
                        mxgaRepository.snapshot,
                    ) { filters, config: TimelineFilterConfig, mxgaEnabled, snapshot ->
                        TimelineVisibility(filters, config, mxgaEnabled, snapshot, platformRegistry)
                    }
                listOf(
                    VisibilityFilterStage(visibilityFlow),
                    GapPolicyFilterStage(gapEnabledFlow),
                )
            } else {
                emptyList()
            }
        val windowStages = if (profile.includeWindowStages) extraWindowStages else emptyList()
        val itemTransformStages =
            if (profile.includeCustomItemTransform && customItemTransform != null) {
                listOf(CustomItemTransformStage(customItemTransform))
            } else {
                emptyList()
            }
        val overlayStages =
            if (profile.includePluginWidgets) {
                listOf(PluginWidgetOverlayStage(timelineProcessorService))
            } else {
                emptyList()
            }
        return TimelineContentPipeline(
            enricherHub = TimelineEnricherHub(enrichers),
            translationStage = translationStage,
            baseOverlayStages = baseOverlayStages,
            filterStages = filterStages,
            windowStages = windowStages,
            itemTransformStages = itemTransformStages,
            overlayStages = overlayStages,
            anchorGuard = anchorGuard,
        )
    }

    companion object {
        fun createPluginOverlayOnly(
            timelineProcessorService: TimelineProcessorService? = timelineProcessorServiceOrNull(),
        ): TimelineContentPipeline =
            TimelineContentPipeline(
                enricherHub = TimelineEnricherHub(listOf(PluginWidgetEnricher(timelineProcessorService))),
                overlayStages = listOf(PluginWidgetOverlayStage(timelineProcessorService)),
            )
    }
}
