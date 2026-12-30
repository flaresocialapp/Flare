package dev.dimension.flare.ui.presenter

import dev.dimension.flare.data.plugin.TimelineProcessorService
import dev.dimension.flare.ui.model.UiPluginWidgetCard
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.pluginPostEntityKey
import dev.dimension.flare.ui.model.withPluginWidgets
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

private const val MAX_DISPLAYED_PLUGIN_WIDGETS_PER_POST = 8

internal fun UiTimelineV2.submitPluginPosts(service: TimelineProcessorService) {
    when (this) {
        is UiTimelineV2.Post -> {
            service.submitPosts(listOf(this))
        }

        is UiTimelineV2.TimelinePostItem -> {
            if (presentation.inlineParents.isEmpty()) {
                service.submitPosts(listOf(displayPost))
            } else {
                val candidates = ArrayList<UiTimelineV2.Post>(1 + presentation.inlineParents.size)
                collectPluginCandidatePostsInto(
                    out = candidates,
                    seenKeys = LinkedHashSet(),
                    stripWidgets = false,
                )
                if (candidates.isNotEmpty()) {
                    service.submitPosts(candidates)
                }
            }
        }

        else -> {}
    }
}

internal fun UiTimelineV2.attachPluginWidgets(service: TimelineProcessorService): UiTimelineV2 =
    withPluginWidgets { target ->
        service.boundedWidgetsForPost(target)
    }

private fun TimelineProcessorService.boundedWidgetsForPost(post: UiTimelineV2.Post): ImmutableList<UiPluginWidgetCard> {
    val widgets = widgetsForPost(post)
    return if (widgets.size > MAX_DISPLAYED_PLUGIN_WIDGETS_PER_POST) {
        widgets.subList(0, MAX_DISPLAYED_PLUGIN_WIDGETS_PER_POST).toImmutableList()
    } else {
        widgets
    }
}

internal fun UiTimelineV2.collectPluginCandidatePosts(stripWidgets: Boolean = false): List<UiTimelineV2.Post> {
    val candidates = ArrayList<UiTimelineV2.Post>()
    collectPluginCandidatePostsInto(
        out = candidates,
        seenKeys = LinkedHashSet(),
        stripWidgets = stripWidgets,
    )
    return candidates
}

internal fun UiTimelineV2.collectPluginCandidatePostsInto(
    out: MutableList<UiTimelineV2.Post>,
    seenKeys: MutableSet<String>?,
    stripWidgets: Boolean,
) {
    when (this) {
        is UiTimelineV2.Post -> {
            val entityKey = pluginPostEntityKey()
            if (seenKeys == null || seenKeys.add(entityKey)) {
                out.add(
                    if (stripWidgets && pluginWidgets.isNotEmpty()) {
                        copy(pluginWidgets = persistentListOf())
                    } else {
                        this
                    },
                )
            }
        }

        is UiTimelineV2.TimelinePostItem -> {
            displayPost.collectPluginCandidatePostsInto(out = out, seenKeys = seenKeys, stripWidgets = stripWidgets)
            presentation.inlineParents.forEach { parent ->
                parent.collectPluginCandidatePostsInto(out = out, seenKeys = seenKeys, stripWidgets = stripWidgets)
            }
        }

        else -> {}
    }
}
