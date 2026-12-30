package dev.dimension.flare.data.datasource.microblog.paging

import androidx.paging.PagingSource
import dev.dimension.flare.model.AccountType
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.model.ReferenceType
import dev.dimension.flare.ui.model.ClickEvent
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.model.UiTranslatableText
import dev.dimension.flare.ui.render.toUi
import dev.dimension.flare.ui.render.toUiPlainText
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Instant

class TimelineIngestPipelineTest {
    @Test
    fun defaultPipelineCollapsesReplyChainsOnlyWhenContextEnablesIt() =
        runTest {
            val parent = post("parent")
            val reply = post("reply", parent = parent)
            val items = listOf(parent, reply)

            val collapsed =
                TimelineIngestPipeline.Default.process(
                    items = items,
                    context =
                        TimelineIngestContext(
                            pagingKey = "home",
                            request = PagingRequest.Refresh,
                            collapseReplyChains = true,
                        ),
                )
            val collapsedReply = assertIs<UiTimelineV2.TimelinePostItem>(collapsed.single())
            assertEquals(reply.statusKey, collapsedReply.statusKey)
            assertEquals(listOf(parent.statusKey), collapsedReply.presentation.inlineParents.map { it.statusKey })

            val unchanged =
                TimelineIngestPipeline.Default.process(
                    items = items,
                    context =
                        TimelineIngestContext(
                            pagingKey = "home",
                            request = PagingRequest.Refresh,
                            collapseReplyChains = false,
                        ),
                )
            assertEquals(items, unchanged)
        }

    @Test
    fun stagesRunInRegistrationOrderAndSupportCustomBatchStages() =
        runTest {
            val first = post("first")
            val duplicate = post("first", content = "duplicate")
            val second = post("second")
            val recordedOrder = mutableListOf<String>()
            val recordedContexts = mutableListOf<TimelineIngestContext>()
            var stage2InputKeys: List<MicroBlogKey> = emptyList()

            val dedupStage =
                TimelineIngestStage { items, context ->
                    recordedOrder += "dedup"
                    recordedContexts += context
                    items.distinctBy { it.statusKey }
                }
            val annotateStage =
                TimelineIngestStage { items, context ->
                    recordedOrder += "annotate"
                    recordedContexts += context
                    stage2InputKeys = items.map { it.statusKey }
                    items.map { item ->
                        val p = item as UiTimelineV2.Post
                        p.copy(content = UiTranslatableText("${p.content.original.raw}:annotated".toUiPlainText()))
                    }
                }
            val context =
                TimelineIngestContext(
                    pagingKey = "custom",
                    request = PagingRequest.Append("cursor-1"),
                    collapseReplyChains = false,
                )

            val output =
                TimelineIngestPipeline(listOf(dedupStage, annotateStage))
                    .process(listOf(first, duplicate, second), context)

            assertEquals(listOf("dedup", "annotate"), recordedOrder)
            assertEquals(listOf(context, context), recordedContexts)
            assertEquals(listOf(first.statusKey, second.statusKey), stage2InputKeys)
            assertEquals(
                listOf("first:annotated", "second:annotated"),
                output.map { (it as UiTimelineV2.Post).content.original.raw },
            )
        }

    @Test
    fun uncachedTimelinePagingSourceRunsIngestPipelineBeforeKeyDedup() =
        runTest {
            val first = post("first")
            val duplicate = post("first", content = "transformed-duplicate")
            val second = post("second")
            var observedInputKeys: List<MicroBlogKey> = emptyList()
            var observedContext: TimelineIngestContext? = null

            val pipeline =
                TimelineIngestPipeline(
                    listOf(
                        TimelineIngestStage { items, context ->
                            observedInputKeys = items.map { it.statusKey }
                            observedContext = context
                            listOf(
                                items[0],
                                (items[1] as UiTimelineV2.Post).copy(statusKey = MicroBlogKey("rewritten", "example.com")),
                                (items[2] as UiTimelineV2.Post).copy(statusKey = items[0].statusKey),
                            )
                        },
                    ),
                )
            val remote =
                object : RemoteLoader<UiTimelineV2> {
                    override suspend fun load(
                        pageSize: Int,
                        request: PagingRequest,
                    ): PagingResult<UiTimelineV2> = PagingResult(listOf(first, duplicate, second))
                }

            val source = remote.toTimelinePagingSource(ingestPipeline = pipeline)
            val page =
                assertIs<PagingSource.LoadResult.Page<String, UiTimelineV2>>(
                    source.load(PagingSource.LoadParams.Refresh(null, 20, false)),
                )

            assertEquals(listOf(first.statusKey, duplicate.statusKey, second.statusKey), observedInputKeys)
            assertEquals(
                TimelineIngestContext(
                    pagingKey = null,
                    request = PagingRequest.Refresh,
                    collapseReplyChains = false,
                ),
                observedContext,
            )
            assertEquals(
                listOf(first.statusKey, MicroBlogKey("rewritten", "example.com")),
                page.data.map { it.statusKey },
            )
            assertEquals(
                2,
                page.data
                    .map { assertNotNull(it.itemKey) }
                    .distinct()
                    .size,
            )
        }

    private fun post(
        id: String,
        parent: UiTimelineV2.Post? = null,
        content: String = id,
    ) = UiTimelineV2.Post(
        platformId = "test",
        images = persistentListOf(),
        sensitive = false,
        contentWarning = null,
        user = null,
        content = UiTranslatableText(content.toUiPlainText()),
        actions = persistentListOf(),
        poll = null,
        statusKey = MicroBlogKey(id, "example.com"),
        card = null,
        createdAt = Instant.fromEpochSeconds(1).toUi(),
        references = listOfNotNull(parent?.let { UiTimelineV2.Post.Reference(it.statusKey, ReferenceType.Reply) }).toImmutableList(),
        clickEvent = ClickEvent.Noop,
        accountType = AccountType.Guest,
    )
}
