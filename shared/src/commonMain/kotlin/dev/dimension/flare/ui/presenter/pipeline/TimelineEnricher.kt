@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.dimension.flare.ui.presenter.pipeline

import dev.dimension.flare.data.database.cache.model.DbPagingTimelineWithStatus
import dev.dimension.flare.data.database.cache.model.preTranslationStatuses
import dev.dimension.flare.data.datasource.microblog.paging.ItemAccessObserver
import dev.dimension.flare.data.plugin.TimelineProcessorService
import dev.dimension.flare.data.translation.PreTranslationService
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.pluginPostEntityKey
import dev.dimension.flare.ui.presenter.collectPluginCandidatePosts
import dev.dimension.flare.ui.presenter.collectPluginCandidatePostsInto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.runningFold
import kotlin.concurrent.atomics.AtomicReference

internal interface TimelineEnricher {
    val submissionRevision: Flow<Long>
        get() = emptyFlow()

    fun onBatchPersisted(
        items: List<DbPagingTimelineWithStatus>,
        allowLongText: Boolean,
    ) {}

    fun onVisibleItems(
        sourceGeneration: Long,
        revision: Long,
        items: List<UiTimelineV2>,
    ) {}

    fun onItemAccessed(item: UiTimelineV2) {}

    fun onRefreshRequested() {}

    fun onSourceReset() {}
}

internal class TimelineEnricherHub(
    val enrichers: List<TimelineEnricher>,
) : TimelineEnricher {
    override val submissionRevision: Flow<Long> =
        if (enrichers.isEmpty()) {
            flowOf(0L)
        } else {
            combine(
                enrichers.map { enricher ->
                    val flow = enricher.submissionRevision
                    val source = if (flow is StateFlow<*>) flow else flow.onStart { emit(0L) }
                    source
                        .distinctUntilChanged()
                        .runningFold(-1L) { count, _ -> count + 1L }
                        .drop(1)
                },
            ) { ticks ->
                ticks.sumOf { it }
            }.distinctUntilChanged()
        }

    override fun onBatchPersisted(
        items: List<DbPagingTimelineWithStatus>,
        allowLongText: Boolean,
    ) {
        enrichers.forEach { it.onBatchPersisted(items, allowLongText) }
    }

    override fun onVisibleItems(
        sourceGeneration: Long,
        revision: Long,
        items: List<UiTimelineV2>,
    ) {
        enrichers.forEach { it.onVisibleItems(sourceGeneration, revision, items) }
    }

    override fun onItemAccessed(item: UiTimelineV2) {
        enrichers.forEach { it.onItemAccessed(item) }
    }

    override fun onRefreshRequested() {
        enrichers.forEach { it.onRefreshRequested() }
    }

    override fun onSourceReset() {
        enrichers.forEach { it.onSourceReset() }
    }
}

internal class PreTranslationEnricher(
    private val service: PreTranslationService,
) : TimelineEnricher {
    override fun onBatchPersisted(
        items: List<DbPagingTimelineWithStatus>,
        allowLongText: Boolean,
    ) {
        val statuses = items.flatMap(DbPagingTimelineWithStatus::preTranslationStatuses).distinctBy { it.id }
        if (statuses.isNotEmpty()) {
            service.enqueueStatuses(statuses, allowLongText = allowLongText)
        }
    }
}

internal class PluginWidgetEnricher(
    private val service: TimelineProcessorService?,
) : TimelineEnricher {
    private val submissionState = AtomicReference(SubmissionState())

    override val submissionRevision: Flow<Long> = service?.processingRevision ?: emptyFlow()

    override fun onVisibleItems(
        sourceGeneration: Long,
        revision: Long,
        items: List<UiTimelineV2>,
    ) {
        val processor = service ?: return
        val candidates = ArrayList<UiTimelineV2.Post>()
        val seenKeys = LinkedHashSet<String>()
        items.forEach { item ->
            item.collectPluginCandidatePostsInto(
                out = candidates,
                seenKeys = seenKeys,
                stripWidgets = false,
            )
        }
        val toSubmit = reserveSubmissions(sourceGeneration, revision, candidates)
        if (toSubmit.isNotEmpty()) {
            processor.submitPosts(toSubmit)
        }
    }

    override fun onItemAccessed(item: UiTimelineV2) {
        val processor = service ?: return
        val candidates = item.collectPluginCandidatePosts()
        if (candidates.isNotEmpty()) {
            processor.submitPosts(candidates)
        }
    }

    override fun onRefreshRequested() {
        service?.clearFailureCooldowns()
    }

    override fun onSourceReset() {
        submissionState.store(SubmissionState())
    }

    private fun reserveSubmissions(
        sourceGeneration: Long,
        revision: Long,
        candidates: List<UiTimelineV2.Post>,
    ): List<UiTimelineV2.Post> {
        while (true) {
            val current = submissionState.load()
            val sameWindow = current.sourceGeneration == sourceGeneration && current.revision == revision
            val previousKeys = if (sameWindow) current.submittedEntityKeys else emptySet()
            if (candidates.isEmpty()) {
                if (sameWindow) {
                    return emptyList()
                }
                val cleared = SubmissionState(sourceGeneration, revision, emptySet())
                if (submissionState.compareAndSet(current, cleared)) {
                    return emptyList()
                }
                continue
            }
            val pending =
                if (sameWindow) {
                    candidates.filter { it.pluginPostEntityKey() !in previousKeys }
                } else {
                    candidates
                }
            if (sameWindow && pending.isEmpty()) {
                return emptyList()
            }
            val nextKeys =
                if (previousKeys.isEmpty()) {
                    pending.mapTo(LinkedHashSet(pending.size)) { it.pluginPostEntityKey() }
                } else {
                    LinkedHashSet<String>(previousKeys.size + pending.size).apply {
                        addAll(previousKeys)
                        pending.forEach { add(it.pluginPostEntityKey()) }
                    }
                }
            val nextState = SubmissionState(sourceGeneration, revision, nextKeys)
            if (submissionState.compareAndSet(current, nextState)) {
                return pending
            }
        }
    }

    private data class SubmissionState(
        val sourceGeneration: Long = Long.MIN_VALUE,
        val revision: Long = Long.MIN_VALUE,
        val submittedEntityKeys: Set<String> = emptySet(),
    )
}

internal class ItemAccessObserverEnricher : TimelineEnricher {
    private val state = AtomicReference(ObserverState())

    fun setPendingObserver(observer: ItemAccessObserver?) {
        updateState { current ->
            if (current.pending === observer) current else current.copy(pending = observer)
        }
    }

    fun onRefreshPresented() {
        updateState { current ->
            if (current.active === current.pending) current else current.copy(active = current.pending)
        }
    }

    fun clearObserver(observer: ItemAccessObserver?) {
        updateState { current ->
            val nextPending = if (current.pending === observer) null else current.pending
            val nextActive = if (current.active === observer) null else current.active
            if (nextPending === current.pending && nextActive === current.active) {
                current
            } else {
                ObserverState(pending = nextPending, active = nextActive)
            }
        }
    }

    override fun onItemAccessed(item: UiTimelineV2) {
        state.load().active?.onItemAccessed(item)
    }

    override fun onSourceReset() {
        state.store(ObserverState())
    }

    private inline fun updateState(transform: (ObserverState) -> ObserverState) {
        while (true) {
            val current = state.load()
            val next = transform(current)
            if (next === current || state.compareAndSet(current, next)) {
                return
            }
        }
    }

    private data class ObserverState(
        val pending: ItemAccessObserver? = null,
        val active: ItemAccessObserver? = null,
    )
}
