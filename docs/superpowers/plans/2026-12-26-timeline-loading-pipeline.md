# Timeline Loading & Content Processing Pipeline Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Refactor Flare's `UiTimelineV2` loading stack into three decoupled layers — focused sync/ingest strategies, a thin raw AndroidX Paging transport, and a Paging-independent `TimelineContentPipeline` with first-class extension seams for async enrichers, sync filters/transforms, and window/cross-item stages.

**Architecture:** Keep AndroidX `Pager`/`PagingItems` strictly as a raw pagination transport (at most one `cachedIn`, zero `PagingData.map`/`filter`), decompose `TimelineRemoteMediator` into `StandardTimelineSyncStrategy`, `HomeTimelineSyncStrategy` (`ReplaceHomeCacheWriter` / `RetainedHistoryGapWriter`), `SharedHomeSyncDelegate` + `SharedHomeCacheResolver`, and standalone `PostContextRemoteMediator`, and run all content processing on raw snapshots inside a `:shared`-internal `TimelineContentPipeline` bridged to `PagingState` via `SnapshotSuccess` with explicit `presentedIndex ↔ rawIndex` mapping. Reuse the same `TimelineContentPipeline` across `TimelinePresenter`, `TimelinePagePresenter`, `StatusContextPresenter` (list + `current`/`header`), `detailPagingFlow` callers, and `ProfileMediaPresenter`.

**Tech Stack:** Kotlin Multiplatform (`:shared` commonMain across Android/JVM/iOS/macOS/WasmJS), Coroutines/Flow, Compose Runtime / Molecule, AndroidX Paging 3, Room 3, Koin (`@Single` / `koinInject`), Kotlinx Immutable Collections & Serialization, Gradle (`:shared:jvmTest`, `:shared:ktlintCheck`).

**Spec:** [docs/superpowers/specs/2026-12-26-timeline-loading-pipeline-design.md](../specs/2026-12-26-timeline-loading-pipeline-design.md)

## Global Constraints

- Public client UI seam (`PagingState<T>`, `TimelineState`, `TimelineReadingState`) and public `TimelinePresenter` constructors/subclasses across `:social:*` and `:feature:*` must remain source-compatible; zero edits to Android / iOS / Desktop / Web UI screens.
- Public loader contracts (`RemoteLoader<T>`, `CacheableRemoteLoader<T>`, `PostContextLoader`, `NotificationTimelineLoader`, `ItemAccessObserver`, and `PagingResult`'s public constructors) remain compatible across `:social:*`, `:feature:plugin`, and `:feature:subscription`.
- Non-timeline loading stacks (`Cacheable`, `PostHandler`, `UserHandler`, `DirectMessageHandler`, `ListHandler`, `ListMemberHandler`, `PluginMarketplacePresenter`) are out of scope.
- `CacheDatabase` Room schema must not change (zero schema/version bumps).
- `TimelineStage`, `TimelineEnricher`, `TimelineIngestStage`, `TimelineContentPipeline`, and `TimelinePipelineFactory` stay `internal` to `:shared` (feature modules bind narrow public service ports like `TimelineProcessorService`).
- Direct subclasses of `public sealed class PagingState.Success` must live in package `dev.dimension.flare.common`.
- Preserve thread contracts: Gap `onActivate` cancels pending startup bookmark synchronously on `Dispatchers.Main.immediate`, ignores duplicate concurrent clicks, executes DB/network work on `PlatformDispatchers.IO`, and delivers completion callbacks & `LoginExpiredException` notifications on `Dispatchers.Main`.
- All new/modified Kotlin files must pass `./gradlew :shared:ktlintCheck` and compile cleanly across KMP targets (JVM, WasmJS, Common metadata).

## Review Focus

1. **Tail-filtered / collapsed prefetch gap**: When a 20-item raw page has items `1..19` filtered out or collapsed into item `0` (`presented.size == 1`), accessing `presented[0]` must still prefetch raw index `19` so infinite scroll loads page 2 instead of stalling. *(Pinned in Task 6 `SnapshotPagingStateTest`)*
2. **Remote no-growth infinite auto-advance loop**: When all cached items are filtered out (`entries.isEmpty()`) and remote `APPEND` completes with `endOfPaginationReached == false` without growing/changing `rawSnapshot` (e.g., duplicate-only remote page), auto-advance must stop and emit `PagingState.Empty` rather than spinning remote requests forever. *(Pinned in Task 6 `SnapshotPagingStateTest`)*
3. **Stale async snapshot / source switch / `refreshSuspend` race**: On rapid source switches or pull-to-refresh, `TimelineContentPipeline` must cancel stale work, `refreshSuspend()` must wait until the processed snapshot matches the refreshed raw generation, and accessing an older captured `SnapshotSuccess` must never send prefetch hints or `onItemAccessed` callbacks to a newer generation. *(Pinned in Tasks 5 & 6 `TimelineContentPipelineTest`, `SnapshotPagingStateTest`)*
4. **Window-stage + `TimelineViewport` refresh anchor relocation**: When filters or a `TimelineWindowStage` map raw index `7` to presented index `2`, `ensureRefreshAnchor` must select raw index `7` (not `2`) so `OffsetFromStartPagingSource.getRefreshKey` anchors to the exact DB row across large prepends. *(Pinned in Tasks 6 & 7 `SnapshotPagingStateTest`, `TimelineIndexRestorationTest`)*
5. **Enricher submission isolation (`overlayRevision` vs `processingRevision` vs filter toggle)**: Bumping `overlayRevision` on a 1,025-item window must submit zero items and keep untouched items referentially identical (`===`); un-filtering a previously hidden item must submit it once; bumping `processingRevision` must resubmit all visible items. *(Pinned in Tasks 4 & 5 `TimelineEnricherTest`, `TimelineContentPipelineTest`)*

---

## File Structure

### Layer 1 — Ingest & Sync (`shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/`)
- **Create** `paging/TimelineIngestPipeline.kt`: `TimelineIngestStage`, `TimelineIngestContext`, `TimelineIngestPipeline`, `CollapseReplyChainsIngestStage` (moved from `TimelineRemoteMediator.kt`).
- **Create** `paging/MixedSyncSource.kt`: internal `MixedSyncSource`, `MixedFetchOptions`, `SyncFetchResult` seam replacing `is MixedRemoteMediator` casts and single-adapter `SortIdProvider`.
- **Delete** `paging/SortIdProvider.kt`: absorbed into `MixedSyncSource`.
- **Create** `paging/TimelineSyncStrategy.kt`: `TimelineSyncStrategy`, `GapLoader`, `StandardTimelineSyncStrategy` (strictly ordinary non-Home cached timelines).
- **Create** `paging/HomeTimelineSyncStrategy.kt`: `HomeTimelineSyncStrategy` (both `retainHistory = false` and `retainHistory = true`), `ReplaceHomeCacheWriter`, `RetainedHistoryGapWriter` (Gap CAS, `sourceHeads` boundary joining, `boundaryStatusId`, fractional-rank `savePreservingOrder`).
- **Create** `paging/SharedHomeCacheResolver.kt`: `@Single SharedHomeCacheResolver`, `SharedHomeMatch`, `SharedHomeSyncDelegate` (replaces `TimelinePresenter.retainedHomeMediator()` without instantiating `TimelinePresenter`s).
- **Modify** `paging/CacheableRemoteLoader.kt`: remove dead `ReportableRemoteLoader`.
- **Modify** `paging/RemoteLoader.kt`: run `TimelineIngestPipeline` inside `toTimelinePagingSource(...)`.
- **Modify** `MixedRemoteMediator.kt` & `MixedTimelinePageLoader.kt`: implement `MixedSyncSource` / `SyncFetchResult`.
- **Modify** `paging/TimelineRemoteMediator.kt`: slim to ~100-line thin `BaseRemoteMediator` adapter selecting `TimelineSyncStrategy` and forwarding `loadGap`; no longer `open`, no longer implements `RemoteLoader<DbPagingTimelineWithStatus>`.
- **Modify** `paging/PostContextRemoteMediator.kt`: extend `BaseRemoteMediator` directly; compose `TimelineIngestPipeline` + `onBatchPersisted` callback.

### Layer 2, 3 & 4 — Raw Transport, Content Pipeline & Snapshot State (`shared/src/commonMain/kotlin/dev/dimension/flare/`)
- **Create** `ui/presenter/pipeline/TimelineEnricher.kt`: `TimelineEnricher`, `TimelineEnricherHub`, `PreTranslationEnricher`, `PluginWidgetEnricher`, `ItemAccessObserverEnricher`.
- **Create** `ui/presenter/pipeline/TimelineRecord.kt`: `TimelineRecord` (`Cached` / `Raw`), `IndexedTimelineItem`, `PresentedEntry`, `RawPagingSnapshot`, `ProcessedTimelineSnapshot`.
- **Create** `ui/presenter/pipeline/TimelineStage.kt`: sealed `TimelineStage` (`TimelineItemStage`, `TimelineFilterStage`, `TimelineWindowStage`), `AnchorGuard`.
- **Create** `ui/presenter/pipeline/TimelineContentPipeline.kt`: `TimelineContentPipeline`, `TimelinePipelineProfile`, `TimelinePipelineFactory`, built-in stages (`TranslationMaterializeStage`, `GapInteractionStage`, `VisibilityFilterStage`, `GapPolicyFilterStage`, `CustomItemTransformStage`, `PluginWidgetOverlayStage`), plus single-list `observeItems(...)` for non-paged callers.
- **Create** `ui/presenter/pipeline/TimelineRawSource.kt`: `TimelineRawSource`, `ViewportRestoringRemoteMediator`, `GapController`, `TimelinePagingController`.
- **Modify** `common/PagingState.kt`: add `internal data class SnapshotSuccess<T : Any>` inside `PagingState.Success` (required in `dev.dimension.flare.common` because `PagingState.Success` is `sealed`) exposing snapshot-bound `items`, `onItemAccessed`, `onPrefetch`, `onRefreshSuspend`, `onRetry`.
- **Create** `ui/presenter/pipeline/SnapshotPagingState.kt`: `toSnapshotPagingState(...)`, finalized `maxCoveredRawIndex` computation, auto-advance + no-growth safety guard, and `presentedIndex → rawIndex` refresh anchor resolution.
- **Create** `ui/presenter/pipeline/TimelineDetailPaging.kt`: `collectDetailPagingState(...)` + `detailPagingFlow(...)` built directly on `TimelineRawSource` + `TimelineContentPipeline` (zero throwaway `TimelinePresenter`).

### Callers & Cleanup
- **Modify** `ui/presenter/home/TimelinePresenter.kt`: slim to ~250–300 lines orchestrating `TimelineRawSource` + `TimelineContentPipeline` + `TimelineEnricherHub` + `TimelineViewport` + `GapController` + `SnapshotPagingState`; expose `processedSnapshotFlow(scope)`.
- **Modify** `ui/presenter/home/MixedTimelinePresenter.kt`: delegate `MixedRemoteMediator` construction to `MixedTimelineLoaderFactory.create(...)`.
- **Modify** `ui/presenter/TimelinePagePresenter.kt`: configure custom transform & anchor guard via `TimelinePresenter`.
- **Modify** `ui/presenter/status/StatusContextPresenter.kt`: replace `rememberPluginWidgetBoundState` with `TimelineContentPipeline.observeItems(...)`.
- **Modify** `ui/presenter/status/StatusSharePresenter.kt`: remove unreachable `continuationFailure`/`sourceFailures` checks.
- **Modify** `ui/presenter/profile/ProfileMediaPresenter.kt`: derive `PagingState<ProfileMedia>` from `TimelinePresenter.processedSnapshotFlow(scope)`.
- **Modify** `ui/presenter/article/ArticlePresenter.kt`, `ui/presenter/gallery/GalleryDetailPresenter.kt`, `ui/presenter/manga/MangaDetailPresenter.kt`: switch imports/calls to `TimelineDetailPaging`.
- **Modify** `ui/presenter/PluginWidgetBinding.kt`: retire `Flow<PagingData>.bindPluginWidgets` and `rememberPluginWidgetBoundState`; retain only shared post candidate extraction & bounded widget attachment helpers used by `PluginWidgetEnricher` / `PluginWidgetOverlayStage`.

### New Seam Tests
- `shared/src/commonTest/kotlin/dev/dimension/flare/data/datasource/microblog/paging/TimelineIngestPipelineTest.kt`
- `shared/src/jvmTest/kotlin/dev/dimension/flare/data/datasource/microblog/paging/SharedHomeCacheResolverTest.kt`
- `shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineEnricherTest.kt`
- `shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineContentPipelineTest.kt`
- `shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/pipeline/SnapshotPagingStateTest.kt`

---

### Task 1: Loader Contract Cleanup & `TimelineIngestPipeline`

**Files:**
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/TimelineIngestPipeline.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/CacheableRemoteLoader.kt:20-29`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/RemoteLoader.kt:28-51`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/TimelineRemoteMediator.kt:82-86,519,635-639,702-824`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/status/StatusSharePresenter.kt:270-273,309-312`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/data/datasource/microblog/paging/TimelineIngestPipelineTest.kt`

**Interfaces:**
- Consumes: `RemoteLoader<UiTimelineV2>`, `PagingRequest`, `UiTimelineV2`
- Produces:
  - `internal data class TimelineIngestContext(val pagingKey: String?, val request: PagingRequest, val collapseReplyChains: Boolean)`
  - `internal fun interface TimelineIngestStage { suspend fun process(items: List<UiTimelineV2>, context: TimelineIngestContext): List<UiTimelineV2> }`
  - `internal class TimelineIngestPipeline(private val stages: List<TimelineIngestStage>) { suspend fun process(items: List<UiTimelineV2>, context: TimelineIngestContext): List<UiTimelineV2>; companion object { val Default: TimelineIngestPipeline } }`
  - `internal object CollapseReplyChainsIngestStage : TimelineIngestStage`
  - `internal fun RemoteLoader<UiTimelineV2>.toTimelinePagingSource(ingestPipeline: TimelineIngestPipeline, collapseReplyChains: Boolean = false): PagingSource<String, UiTimelineV2>` (keeping existing public `toTimelinePagingSource()` delegating to default)

- [ ] **Step 1: Write failing tests in `TimelineIngestPipelineTest.kt`**

```kotlin
class TimelineIngestPipelineTest {
    @Test
    fun defaultPipelineCollapsesReplyChainsOnlyWhenContextEnablesIt() = runTest {
        // parent + reply pointing to parent via ReferenceType.Reply
        // collapseReplyChains = true -> single item with inlineParents = [parent]
        // collapseReplyChains = false -> both items unchanged
    }

    @Test
    fun stagesRunInRegistrationOrderAndSupportCustomBatchStages() = runTest {
        // Two custom TimelineIngestStage instances (filter/dedup + annotate)
        // Assert stage 2 receives stage 1's output in exact order
    }

    @Test
    fun uncachedTimelinePagingSourceRunsIngestPipelineBeforeKeyDedup() = runTest {
        // RemoteLoader returning duplicate/transformable items wrapped with custom ingestPipeline
        // Assert PagingSource.load(Refresh) applies ingestPipeline before seenKeys dedup
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datasource.microblog.paging.TimelineIngestPipelineTest"`
Expected: FAIL (unresolved `TimelineIngestPipeline`, `TimelineIngestContext`, `TimelineIngestStage`).

- [ ] **Step 3: Implement `TimelineIngestPipeline.kt` and clean up `CacheableRemoteLoader.kt`, `RemoteLoader.kt`, `TimelineRemoteMediator.kt`, `StatusSharePresenter.kt`**

- Move `internal fun List<UiTimelineV2>.collapseReplyChains(): List<UiTimelineV2>` from `TimelineRemoteMediator.kt` into `TimelineIngestPipeline.kt` (preserving identical cycle-breaking and `inlineParents` ordering semantics) and wrap it in `CollapseReplyChainsIngestStage`.
- Delete `ReportableRemoteLoader` from `CacheableRemoteLoader.kt` and its `if (loader is ReportableRemoteLoader)` block from `TimelineRemoteMediator.kt`.
- Add `ingestPipeline: TimelineIngestPipeline = TimelineIngestPipeline.Default` to `TimelineRemoteMediator` and replace direct `.collapseReplyChains()` calls in `fetchPage()` and `timeline()` with `ingestPipeline.process(...)`.
- Add `internal fun RemoteLoader<UiTimelineV2>.toTimelinePagingSource(ingestPipeline: TimelineIngestPipeline, collapseReplyChains: Boolean = false)` in `RemoteLoader.kt` so `load()` runs `ingestPipeline.process(result.data, TimelineIngestContext(null, request, collapseReplyChains))` before `seenKeys` deduplication; keep public `toTimelinePagingSource()` delegating with `collapseReplyChains = false`.
- Remove unreachable `result.continuationFailure?.let { throw it }` and `result.sourceFailures.firstOrNull()?.let { throw it }` lines in `StatusSharePresenter.kt`.

- [ ] **Step 4: Run tests and ktlint**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datasource.microblog.paging.TimelineIngestPipelineTest" --tests "dev.dimension.flare.data.datasource.microblog.paging.TimelineRemotePagingSourceTest" --tests "dev.dimension.flare.data.datasource.microblog.paging.TimelineGapTest" :shared:ktlintCheck`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/TimelineIngestPipeline.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/CacheableRemoteLoader.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/RemoteLoader.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/TimelineRemoteMediator.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/status/StatusSharePresenter.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/data/datasource/microblog/paging/TimelineIngestPipelineTest.kt
git commit -m "refactor(timeline): extract TimelineIngestPipeline and remove dead ReportableRemoteLoader"
```

---

### Task 2: Extract `MixedSyncSource` & `SyncFetchResult` Seam (Eliminate `is MixedRemoteMediator` & `SortIdProvider`)

**Files:**
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/MixedSyncSource.kt`
- Delete: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/SortIdProvider.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/MixedRemoteMediator.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/MixedTimelinePageLoader.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/TimelineRemoteMediator.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/home/MixedTimelinePresenter.kt:79-91,134-146`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/data/datasource/microblog/MixedTimelinePageLoaderTest.kt`, `MixedRemoteMediatorTest.kt`, `TimelineGapTest.kt`

**Interfaces:**
- Consumes: `CacheableRemoteLoader<UiTimelineV2>`, `PagingRequest`, `PagingResult<UiTimelineV2>`
- Produces:
  - `internal data class SyncFetchResult(val data: List<UiTimelineV2> = emptyList(), val nextKey: String? = null, val previousKey: String? = null, val continuationFailure: Throwable? = null, val sourceFailures: List<Throwable> = emptyList(), val sourceHeads: Map<String, List<String>> = emptyMap(), val refreshedSources: Set<String> = emptySet(), val refreshedRecommendations: Set<String> = emptySet())`
  - `internal data class MixedFetchOptions(val cachedItemKeys: suspend (List<UiTimelineV2>) -> Set<String> = { emptySet() }, val refreshWithoutGap: Set<String> = emptySet(), val publishAll: Boolean = false, val boundary: Map<String, List<String>> = emptyMap(), val canPublish: suspend (UiTimelineV2) -> Boolean = { true })`
  - `internal interface MixedSyncSource { val ordersByTime: Boolean; suspend fun fetchSyncPage(pageSize: Int, request: PagingRequest, options: MixedFetchOptions): SyncFetchResult; fun continuationIdentity(cursor: String): String; fun splitContinuation(nextKey: String?, boundarySources: Set<String>): Pair<String?, String?>; fun mergeTailContinuation(previous: String?, updates: String?, refreshedRecommendations: Set<String> = emptySet(), preserveRecommendations: Boolean = false): String?; fun drainPendingSync(nextKey: String): SyncFetchResult; suspend fun sortId(item: UiTimelineV2): Long? }`
  - `internal fun PagingResult<UiTimelineV2>.toSyncFetchResult(): SyncFetchResult`

- [ ] **Step 1: Add a seam test in `MixedTimelinePageLoaderTest.kt` asserting `MixedRemoteMediator` satisfies `MixedSyncSource` without concrete casts**

```kotlin
@Test
fun mixedRemoteMediatorExposesMixedSyncSourceSeam() = runTest {
    val loader = MixedRemoteMediator(database, listOf(source), TimelineMergePolicy.Time)
    val syncSource: MixedSyncSource = loader
    assertTrue(syncSource.ordersByTime)
    val result = syncSource.fetchSyncPage(10, PagingRequest.Refresh, MixedFetchOptions())
    assertEquals(listOf("1"), result.data.map { it.statusKey.id })
    assertNotNull(syncSource.sortId(result.data.first()))
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datasource.microblog.MixedTimelinePageLoaderTest"`
Expected: FAIL (unresolved `MixedSyncSource`, `MixedFetchOptions`).

- [ ] **Step 3: Implement `MixedSyncSource.kt`, update `MixedRemoteMediator`, `MixedTimelinePageLoader`, `MixedTimelinePresenter`, and `TimelineRemoteMediator`**

- Create `MixedSyncSource.kt` with `SyncFetchResult`, `MixedFetchOptions`, `MixedSyncSource`, and `PagingResult.toSyncFetchResult()` / `SyncFetchResult.toPagingResult()`.
- In `MixedTimelinePageLoader`, implement `loadSyncPage(...) : SyncFetchResult` and `drainPendingSync(nextKey: String): SyncFetchResult`, with existing `loadPage(...)` and `drainPending(...)` delegating and calling `.toPagingResult()` so existing tests stay green.
- Make `MixedRemoteMediator` implement `MixedSyncSource` (holding a lazy `pageLoader` instance for sync operations rather than re-allocating on every call, preserving exact `sortId()` formula `-createdAt * 10_000L + tieBreaker`) and delete `SortIdProvider.kt`.
- In `TimelineRemoteMediator`, replace `val mixedPageLoader = (loader as? MixedRemoteMediator)?.pageLoader()`, all 9 `loader is MixedRemoteMediator` checks, and `(loader as? SortIdProvider)` with `private val mixedSource: MixedSyncSource? = loader as? MixedSyncSource`.
- In `MixedTimelinePresenter.kt`, replace duplicated `MixedRemoteMediator(...)` construction in both `MixedTimelinePresenter` and `SystemHomeMixedTimelinePresenter` with `MixedTimelineLoaderFactory.create(loaders, mergePolicy)`.

- [ ] **Step 4: Run tests and ktlint**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datasource.microblog.MixedTimelinePageLoaderTest" --tests "dev.dimension.flare.data.datasource.microblog.MixedRemoteMediatorTest" --tests "dev.dimension.flare.data.datasource.microblog.paging.TimelineGapTest" --tests "dev.dimension.flare.ui.presenter.home.TimelinePresenterBindingTest" :shared:ktlintCheck`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add -A shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/ \
  shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/home/MixedTimelinePresenter.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/data/datasource/microblog/MixedTimelinePageLoaderTest.kt
git commit -m "refactor(timeline): introduce MixedSyncSource seam and remove SortIdProvider"
```

---

### Task 3: Decompose `TimelineRemoteMediator` into Sync Strategies, `SharedHomeCacheResolver`, and Standalone `PostContextRemoteMediator`

**Files:**
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/TimelineSyncStrategy.kt`
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/HomeTimelineSyncStrategy.kt`
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/SharedHomeCacheResolver.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/TimelineRemoteMediator.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/PostContextRemoteMediator.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/home/TimelinePresenter.kt` (wire `SharedHomeCacheResolver` instead of `retainedHomeMediator()`)
- Test: `shared/src/jvmTest/kotlin/dev/dimension/flare/data/datasource/microblog/paging/SharedHomeCacheResolverTest.kt`

**Interfaces:**
- Consumes: `CacheableRemoteLoader<UiTimelineV2>`, `MixedSyncSource`, `TimelineIngestPipeline`, `HomeTimelineRefreshSessions`, `CacheDatabase`, `SettingsRepository`, `AppDatabase`, `PlatformRegistry`, `TimelineResolver`
- Produces:
  - `internal interface TimelineSyncStrategy { val pagingKey: String; suspend fun initialize(): RemoteMediator.InitializeAction; suspend fun load(loadType: LoadType, pageSize: Int): RemoteMediator.MediatorResult }`
  - `internal interface GapLoader { suspend fun loadGap(gap: UiTimelineV2.Gap, pageSize: Int = 20): GapLoadResult }`
  - `internal class StandardTimelineSyncStrategy(...) : TimelineSyncStrategy`
  - `internal class HomeTimelineSyncStrategy(..., private val retainHistory: Boolean) : TimelineSyncStrategy, GapLoader`
  - `internal data class SharedHomeMatch(val tabId: String, val accountKeys: Set<MicroBlogKey>, val refreshSession: HomeTimelineRefreshSessions.Session)`
  - `@Single internal class SharedHomeCacheResolver(settingsRepository, appDatabase, platformRegistry, timelineResolver, refreshSessions) { suspend fun resolve(pagingKey: String): SharedHomeMatch? }`
  - `internal class SharedHomeSyncDelegate(...) : TimelineSyncStrategy`
  - `internal class TimelineRemoteMediator(...) : BaseRemoteMediator<OffsetFromStartPagingKey, TimelinePageItem>(), GapLoader` (final ~100-line adapter; no longer `open`, no longer implements `RemoteLoader<DbPagingTimelineWithStatus>`)
  - `internal class PostContextRemoteMediator(...) : BaseRemoteMediator<OffsetFromStartPagingKey, TimelinePageItem>()` (standalone; no longer subclasses `TimelineRemoteMediator`)

- [ ] **Step 1: Write failing tests in `SharedHomeCacheResolverTest.kt`**

```kotlin
class SharedHomeCacheResolverTest {
    @Test fun returnsNullWhenRememberHomeTimelinePositionIsDisabled() = runBlocking { /* assertNull(resolver.resolve("home_key")) */ }
    @Test fun matchesActiveHomeTabWithoutInstantiatingTimelinePresenters() = runBlocking {
        // Configure homeSlots with matching spec + account in AppDatabase
        // Assert SharedHomeMatch has tabId, accountKeys, and shared refreshSession
    }
    @Test fun skipsBrokenAndMissingAccountTabsAndCancelsWhenAccountIsDeleted() = runBlocking {
        // Mirrors TimelineSharedCacheTest edge cases directly against SharedHomeCacheResolver
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datasource.microblog.paging.SharedHomeCacheResolverTest"`
Expected: FAIL (unresolved `SharedHomeCacheResolver`).

- [ ] **Step 3: Implement `TimelineSyncStrategy.kt`, `HomeTimelineSyncStrategy.kt`, `SharedHomeCacheResolver.kt`, slim `TimelineRemoteMediator.kt`, and decouple `PostContextRemoteMediator.kt`**

- **`StandardTimelineSyncStrategy`**: handles ordinary non-Home (`retainHistory == null`) load/save: `DbPagingKey` refresh/prepend/append, `TimelineIngestPipeline`, prepend min-sortId shift & Snowflake rebase, append existing-sortId preservation, refresh stale-row cleanup, post-commit `onBatchPersisted` callback.
- **`HomeTimelineSyncStrategy`**: handles both `retainHistory = false` and `retainHistory = true` Home timelines:
  - Serializes `REFRESH` with `refreshSession.mutex`, persists `accountKeys`/`sourceHeads` via `dao.updatePage(...)`, enforces optimistic-concurrency check `dao.getPagingKeyMetadata(pagingKey) != before`, uses `MixedSyncSource.fetchSyncPage(...)` and `cachedNextKey` frontier cache, and records `refreshSession.refreshedSources` on `REFRESH` regardless of `retainHistory`.
  - Delegates row writes to two focused internal collaborators in the same file: `ReplaceHomeCacheWriter` (`retainHistory == false`) and `RetainedHistoryGapWriter` (`retainHistory == true`, owning Gap creation/CAS `loadGap`, `boundaryStatusId`, `hasJoinedSingleSourceGap`, `savePreservingOrder`).
- **`SharedHomeCacheResolver`**: inspects `settingsRepository.homeTimelineTabs` + `appDatabase.accountDao().allAccounts()` + `platformRegistry` + `timelineResolver.resolveLoader(tab)` / `timelineResolver.accountKeys(tab)` directly (for `isSystemHomeMixedTimeline` tabs, resolves enabled non-system-mixed tabs via `MixedTimelineLoaderFactory.create(...)` matching `SystemHomeMixedTimelinePresenter`'s pagingKey!). Never touches `TimelinePresenterFactory`.
- **`SharedHomeSyncDelegate`**: lazily calls `SharedHomeCacheResolver.resolve(loader.pagingKey)` on remote write; if matched, constructs `HomeTimelineSyncStrategy(retainHistory = true, ...)` and handles `supportPrepend` initial head refresh (`refreshSharedHomeOnPrepend`), otherwise delegates to `StandardTimelineSyncStrategy`.
- **`TimelineRemoteMediator`**: thin `BaseRemoteMediator` adapter selecting `HomeTimelineSyncStrategy`, `SharedHomeSyncDelegate`, or `StandardTimelineSyncStrategy`, forwarding `initialize()`, `doLoad()`, `onError()`, and `loadGap()`. Keep existing constructor default parameters (plus optional `sharedHomeResolver` / `onBatchPersisted`) so `TimelineGapTest` and `TimelineSharedCacheTest` compile unchanged.
- **`PostContextRemoteMediator`**: extend `BaseRemoteMediator<OffsetFromStartPagingKey, TimelinePageItem>()` directly, replace inherited `timeline(...)` call with `loader.load(...)` + `ingestPipeline.process(...)` + `sourceFailures` notification, and invoke `onBatchPersisted` callback after commit.
- Update `TimelinePresenter.kt` to inject `SharedHomeCacheResolver` and delete `retainedHomeMediator()` and the `TimelinePresenterFactory` injection!

- [ ] **Step 4: Run all sync, gap, shared-cache, and post-context tests + ktlint**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datasource.microblog.paging.SharedHomeCacheResolverTest" --tests "dev.dimension.flare.data.datasource.microblog.paging.TimelineGapTest" --tests "dev.dimension.flare.data.datasource.microblog.paging.TimelineRemoteMediatorAppendTest" --tests "dev.dimension.flare.data.datasource.microblog.PostContextRemoteMediatorTest" --tests "dev.dimension.flare.ui.presenter.TimelineSharedCacheTest" --tests "dev.dimension.flare.data.datasource.microblog.paging.TimelineStartupTest" --tests "dev.dimension.flare.data.datasource.microblog.paging.TimelineColdLoadAndKeysetTest" :shared:ktlintCheck`
Expected: PASS (all existing 2,477+ lines of gap/shared-cache/context tests green!)

- [ ] **Step 5: Commit**

```bash
git add -A shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/ \
  shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/home/TimelinePresenter.kt \
  shared/src/jvmTest/kotlin/dev/dimension/flare/data/datasource/microblog/paging/SharedHomeCacheResolverTest.kt
git commit -m "refactor(timeline): decompose TimelineRemoteMediator strategies and decouple PostContextRemoteMediator"
```

---

### Task 4: Build `TimelineEnricher` Lifecycle & Built-in Enrichers

**Files:**
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineEnricher.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/PluginWidgetBinding.kt` (extract reusable `collectPluginCandidatePosts` / `attachPluginWidgets` helpers without breaking existing callers yet)
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineEnricherTest.kt`

**Interfaces:**
- Consumes: `PreTranslationService`, `TimelineProcessorService?`, `ItemAccessObserver`, `DbPagingTimelineWithStatus`, `UiTimelineV2`
- Produces:
  - `internal interface TimelineEnricher`:
    - `val submissionRevision: Flow<Long> get() = emptyFlow()`
    - `fun onBatchPersisted(items: List<DbPagingTimelineWithStatus>, allowLongText: Boolean) {}`
    - `fun onVisibleItems(sourceGeneration: Long, revision: Long, items: List<UiTimelineV2>) {}`
    - `fun onItemAccessed(item: UiTimelineV2) {}`
    - `fun onRefreshRequested() {}`
    - `fun onSourceReset() {}`
  - `internal class TimelineEnricherHub(val enrichers: List<TimelineEnricher>)`: fans out lifecycle events + combines `submissionRevision` ticks.
  - `internal class PreTranslationEnricher(private val service: PreTranslationService) : TimelineEnricher`
  - `internal class PluginWidgetEnricher(private val service: TimelineProcessorService?) : TimelineEnricher`
  - `internal class ItemAccessObserverEnricher : TimelineEnricher` (exposes `setPendingObserver(observer: ItemAccessObserver?)`, `onRefreshPresented()`, `clearObserver(observer: ItemAccessObserver?)`)

- [ ] **Step 1: Write failing tests in `TimelineEnricherTest.kt` (including Review Focus #5)**

```kotlin
class TimelineEnricherTest {
    @Test
    fun pluginWidgetEnricherSubmitsNewVisiblePostsOnceAndSkipsDuplicatesWithinSameRevision() {
        // 1,025 posts submitted on generation=1, revision=0 -> 1,025 submitted
        // Calling onVisibleItems again with same generation=1, revision=0 -> 0 new submissions
        // Adding 1 newly visible (un-filtered) post -> only that 1 post submitted
        // Bumping revision=1 -> all 1,026 visible posts resubmitted
    }

    @Test
    fun pluginWidgetEnricherResubmitsOnItemAccessedAndClearsCooldownOnRefresh() {
        // onItemAccessed(post) -> resubmits post (LRU recovery)
        // onRefreshRequested() -> calls service.clearFailureCooldowns()
    }

    @Test
    fun itemAccessObserverEnricherPromotesPendingOnRefreshPresentedAndStopsImmediatelyOnClear() {
        // setPendingObserver(obs1) -> onItemAccessed before onRefreshPresented -> NOT forwarded
        // onRefreshPresented() -> onItemAccessed -> forwarded to obs1
        // clearObserver(obs1) -> onItemAccessed -> NOT forwarded
    }

    @Test
    fun preTranslationEnricherEnqueuesDistinctStatusesAfterCommit() {
        // onBatchPersisted(rows, allowLongText = true) -> enqueues distinct status IDs with allowLongText = true
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.presenter.pipeline.TimelineEnricherTest"`
Expected: FAIL (unresolved `TimelineEnricher`, `PluginWidgetEnricher`, `ItemAccessObserverEnricher`).

- [ ] **Step 3: Implement `TimelineEnricher.kt`**

- `PluginWidgetEnricher`: maintains a bounded tracking key `(sourceGeneration: Long, revision: Long, submittedEntityKeys: MutableSet<String>)` guarded for thread safety (single pipeline writer / synchronized lock); skips `UiTimelineV2.Gap`; collects `displayPost` + `inlineParents` via existing candidate-extraction logic so reposts & inline parents are submitted identically to `TimelinePluginWidgetPresenterTest`; clears `submittedEntityKeys` when `sourceGeneration` or `revision` changes or `onSourceReset()` runs.
- `ItemAccessObserverEnricher`: uses `AtomicReference<ItemAccessObserver?>` for `pendingObserver` and `activeObserver` with `compareAndSet` on `clearObserver(observer)`, matching the exact race-free switch semantics of `TimelinePresenter`.
- `PreTranslationEnricher`: delegates `onBatchPersisted` to `service.enqueueStatuses(items.flatMap(DbPagingTimelineWithStatus::preTranslationStatuses).distinctBy { it.id }, allowLongText = allowLongText)`.

- [ ] **Step 4: Run tests and ktlint**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.presenter.pipeline.TimelineEnricherTest" :shared:ktlintCheck`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineEnricher.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineEnricherTest.kt
git commit -m "feat(timeline): add TimelineEnricher lifecycle and built-in enrichers"
```

---

### Task 5: Build Paging-Independent `TimelineContentPipeline` & Built-in Stages

**Files:**
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineRecord.kt`
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineStage.kt`
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineContentPipeline.kt`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineContentPipelineTest.kt`

**Interfaces:**
- Consumes: `TimelinePageItem`, `TimelineEnricherHub`, `TimelineVisibility`, `TranslationDisplayOptions`, `TimelineProcessorService?`, `UiTimelineV2`
- Produces:
  - `internal sealed interface TimelineRecord { val stableKey: String; val cacheToken: Any; data class Cached(val pageItem: TimelinePageItem) : TimelineRecord; data class Raw(val item: UiTimelineV2) : TimelineRecord }`
  - `internal data class IndexedTimelineItem(val item: UiTimelineV2, val rawIndex: Int, val maxCoveredRawIndex: Int = rawIndex, val recordToken: Any)`
  - `internal data class PresentedEntry(val item: UiTimelineV2, val rawIndex: Int, val maxCoveredRawIndex: Int)`
  - `internal data class RawPagingSnapshot(val sourceGeneration: Long, val items: ItemSnapshotList<TimelineRecord>, val loadState: CombinedLoadStates, val contextLoadStates: LoadStates? = null)`
  - `internal data class ProcessedTimelineSnapshot(val sourceGeneration: Long, val entries: ImmutableList<PresentedEntry>, val rawSnapshotRef: ItemSnapshotList<TimelineRecord>, val loadState: CombinedLoadStates, val contextLoadStates: LoadStates? = null)`
  - `internal fun interface AnchorGuard { fun isAnchored(item: UiTimelineV2): Boolean }`
  - `internal sealed interface TimelineStage`:
    - `TimelineItemStage<Input : Any>` (overlay/transform with `inputFlow: Flow<Input>`, `apply(item: UiTimelineV2, input: Input): UiTimelineV2`, `memoizePerItem: Boolean = true`)
    - `TimelineFilterStage<Input : Any>` (filter with `inputFlow: Flow<Input>`, `respectsAnchorGuard: Boolean = true`, `isVisible(item: UiTimelineV2, input: Input): Boolean`)
    - `TimelineWindowStage<Input : Any>` (cross-item window stage with `inputFlow: Flow<Input>`, `transform(items: List<IndexedTimelineItem>, input: Input): List<IndexedTimelineItem>`)
  - `internal data class TimelinePipelineProfile(...)` (explicit flags/profiles: `DefaultTimeline`, `DetailList`, `PluginOverlayOnly`)
  - `internal class TimelineContentPipeline(...)`:
    - `fun process(rawSnapshots: Flow<RawPagingSnapshot>, dispatcher: CoroutineDispatcher = PlatformDispatchers.Default): Flow<ProcessedTimelineSnapshot>`
    - `fun observeItems(items: Flow<List<UiTimelineV2>>, dispatcher: CoroutineDispatcher = PlatformDispatchers.Default): Flow<ImmutableList<UiTimelineV2>>` (reused by `StatusContextPresenter` for `current` + `header`)
  - `@Single internal class TimelinePipelineFactory(...)` (central `:shared`-internal assembly of all built-in stages & enrichers in deterministic order)

- [ ] **Step 1: Write failing tests in `TimelineContentPipelineTest.kt` (including Review Focus #3 & #5)**

```kotlin
class TimelineContentPipelineTest {
    @Test
    fun runsStagesInExactOrderAndNeverSubmitsFilteredOutPostsToEnricher() = runTest {
        // Materialize -> Filter (drops muted post, keeps anchored focal post) -> Window -> ItemTransform -> EnricherSubmit -> Overlay
        // Assert muted post is NOT in fakeService.submittedKeys, focal post IS kept despite matching keyword filter
    }

    @Test
    fun overlayRevisionBumpPreservesReferentialIdentityForUntouchedItemsAndNeverResubmits() = runTest {
        // 1,025 items; emit card for item[0] only
        // Assert fakeService.submittedKeys count unchanged (0 resubmissions)
        // Assert presented[0] updated with card, while presented[1] === previousPresented[1] (exact reference identity!)
    }

    @Test
    fun windowStageCompactsAdjacentItemsAndFinalizesMaxCoveredRawIndex() = runTest {
        // Custom TimelineWindowStage merging raw indices 1,2,3 into one entry (rawIndex=1, maxCoveredRawIndex=3)
        // Plus raw index 4 filtered out -> entry for 1..3 gets finalized maxCoveredRawIndex = 4 (last raw index!)
    }

    @Test
    fun rapidRawSnapshotEmissionsCancelStaleWorkAndOutputMatchesLatestGeneration() = runTest {
        // Slow stage on generation 1 followed immediately by generation 2
        // Assert emitted ProcessedTimelineSnapshot carries generation 2 items + generation 2 loadState together
    }

    @Test
    fun observeItemsReusesSameEnricherAndOverlayStagesForNonPagedStatusContextHeader() = runTest {
        // observeItems(flowOf(listOf(parent, focal))) with PluginOverlayOnly profile
        // Assert submission on initial + processingRevision bump, bounded 8 cards on overlayRevision bump
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.presenter.pipeline.TimelineContentPipelineTest"`
Expected: FAIL (unresolved `TimelineContentPipeline`, `TimelineStage`, `TimelineRecord`).

- [ ] **Step 3: Implement `TimelineRecord.kt`, `TimelineStage.kt`, and `TimelineContentPipeline.kt`**

- Implement deterministic 6-step pipeline execution inside `TimelineContentPipeline`:
  1. **Materialize & Base Overlays**: `TranslationMaterializeStage` (`Cached` → `pageItem.toUi(translationOptions)`, `Raw` → `item`) + `GapInteractionStage` (binds `gapActivity` + `onActivate`).
  2. **Visibility Filters** (`VisibilityFilterStage`, `GapPolicyFilterStage`): when `stage.respectsAnchorGuard && anchorGuard.isAnchored(item)`, bypass filter.
  3. **Window Stages**: run registered `TimelineWindowStage`s in order on `List<IndexedTimelineItem>`.
  4. **Custom Item Transforms**: run `CustomItemTransformStage` (skipping `UiTimelineV2.Gap`).
  5. **Enricher Submission**: invoke `enricherHub.onVisibleItems(sourceGeneration, submissionRevision, visibleItems)` (no-op for already-submitted keys in current `(sourceGeneration, submissionRevision)`).
  6. **Reactive Overlays**: run `PluginWidgetOverlayStage` (and future overlay stages) with per-item memoization map scoped to the active snapshot (`HashMap<Any, MemoizedItem>` pruned to current snapshot tokens after each pass so evicted rows never leak memory; if `inputItem === prevInput && overlayOutput === prevOutput`, return exact `prevResult`).
- Finalize `maxCoveredRawIndex` on the resulting `List<PresentedEntry>` against `rawSnapshot.size`:
  - `i < lastIndex`: `maxOf(entry.maxCoveredRawIndex, entries[i + 1].rawIndex - 1)`
  - `i == lastIndex`: `maxOf(entry.maxCoveredRawIndex, rawCount - 1)`
- Short-circuit empty `rawSnapshot` synchronously (no background thread hop) while preserving exact `loadState`/`contextLoadStates`/`sourceGeneration`.
- Use `combine` + `conflate()` + `mapLatest { withContext(dispatcher) { ... } }` so stale computations cancel immediately.

- [ ] **Step 4: Run tests and ktlint**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.presenter.pipeline.TimelineContentPipelineTest" :shared:ktlintCheck`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineRecord.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineStage.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineContentPipeline.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineContentPipelineTest.kt
git commit -m "feat(timeline): implement Paging-independent TimelineContentPipeline and stages"
```

---

### Task 6: Build `TimelineRawSource` & `SnapshotPagingState` (Index Mapping, Auto-Advance, `refreshSuspend`)

**Files:**
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/common/PagingState.kt:112-160` (add `internal data class SnapshotSuccess<T : Any>` inside `PagingState.Success`)
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineRawSource.kt`
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/SnapshotPagingState.kt`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/pipeline/SnapshotPagingStateTest.kt`

**Interfaces:**
- Consumes: `PagingItems<TimelineRecord>`, `PagingState`, `ProcessedTimelineSnapshot`, `TimelineSyncStrategy`, `GapLoader`, `TimelineViewport`, `TimelineEnricherHub`, `TimelineDbPageCache`, `OffsetFromStartPagingSource`
- Produces:
  - `PagingState.Success.SnapshotSuccess<T : Any>` (in `dev.dimension.flare.common`)
  - `internal class ViewportRestoringRemoteMediator(...) : RemoteMediator<OffsetFromStartPagingKey, TimelinePageItem>()`
  - `internal class GapController(...) { val activity: StateFlow<Map<String, LoadState>>; fun reset(); fun activate(gap: UiTimelineV2.Gap, mediator: GapLoader?, onInserted: (List<String>) -> Unit) }`
  - `internal class TimelineRawSource(...) { fun createRawPager(scope: CoroutineScope, enricherHub: TimelineEnricherHub, ...): Flow<PagingData<TimelineRecord>> }`
  - `internal interface TimelinePagingController { val rawItems: PagingItems<TimelineRecord>; suspend fun refreshSuspend(); fun retry(); fun onItemAccessed(item: UiTimelineV2) }`
  - `internal class AutoAdvanceTracker { fun nextPrefetchIndex(snapshot: ProcessedTimelineSnapshot, restorationBlocking: Boolean): Int?; fun isNoGrowthStopped(snapshot: ProcessedTimelineSnapshot): Boolean; fun reset() }`
  - `internal fun ProcessedTimelineSnapshot.toPagingState(rawItems: PagingItems<TimelineRecord>, prefetchDistance: Int, autoAdvanceStopped: Boolean, onRefreshSuspend: suspend () -> Unit, onRetry: () -> Unit, onItemAccessed: (UiTimelineV2) -> Unit): PagingState<UiTimelineV2>`
  - `internal fun ProcessedTimelineSnapshot.resolveRawAnchorIndex(presentedIndex: Int?): Int?`

- [ ] **Step 1: Write failing tests in `SnapshotPagingStateTest.kt` (pinning Review Focus #1, #2, #3, #4)**

```kotlin
class SnapshotPagingStateTest {
    @Test
    fun accessingLastPresentedItemWhenTailIsFilteredPrefetchesLastRawIndex() {
        // Review Focus #1: raw size 20, presented has 1 entry (rawIndex=0, maxCoveredRawIndex=19)
        // Call success[0] -> asserts raw accessed at 0 AND prefetch called at 19
    }

    @Test
    fun autoAdvanceStopsWithEmptyWhenRemoteAppendReturnsWithoutGrowingRawSnapshot() {
        // Review Focus #2: raw size 20, entries empty, source.append=EndOfList, mediator.append=NotLoading(false)
        // First pass returns prefetch index 19; append transitions Loading -> NotLoading(false) with raw size still 20
        // Assert isNoGrowthStopped == true, nextPrefetchIndex == null, and toPagingState returns PagingState.Empty
    }

    @Test
    fun staleCapturedSnapshotSuccessDoesNotFirePrefetchOrItemAccessOnNewerRawGeneration() {
        // Review Focus #3: rawSnapshotRef !== current rawItems.itemSnapshotList
        // Accessing olderSnapshot[0] returns its captured item, invokes 0 prefetch and 0 onItemAccessed calls
    }

    @Test
    fun resolveRawAnchorIndexMapsPresentedIndexToExactOriginRawIndex() {
        // Review Focus #4: presented[2] came from rawIndex=7 -> resolveRawAnchorIndex(2) == 7
    }

    @Test
    fun refreshSuspendWaitsForProcessedSnapshotMatchingRefreshedRawGeneration() = runTest {
        // Review Focus #3: rawItems.refreshSuspend() completes at gen=2 while pipeline emits gen=2 slightly later
        // Assert onRefreshSuspend suspends until processedSnapshot.rawSnapshotRef === refreshedSnapshot
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.presenter.pipeline.SnapshotPagingStateTest"`
Expected: FAIL (unresolved `SnapshotSuccess`, `AutoAdvanceTracker`, `toPagingState`).

- [ ] **Step 3: Implement `SnapshotSuccess` in `PagingState.kt`, `TimelineRawSource.kt`, and `SnapshotPagingState.kt`**

- In `PagingState.kt`: add `internal data class SnapshotSuccess<T : Any>` inside `PagingState.Success` holding `items: ImmutableList<T>`, `snapshotIdentity: Any` (used for stale-snapshot identity check), `isCurrentSnapshot: () -> Boolean`, `onAccess: (index: Int, item: T) -> Unit`, `onRefresh: suspend () -> Unit`, `onRetry: () -> Unit`, `isRefreshing`, `appendState`, `sourceAppendState`. Ensure `itemKey` reserves `PagingPlaceholder.Key to index` and `peek(index)` never triggers `onAccess` (preserving `PagingStatePublicationTest` invariants!).
- In `TimelineRawSource.kt`:
  - `ViewportRestoringRemoteMediator`: extracts the named wrapper replacing the anonymous `RemoteMediator` in `TimelinePresenter.kt`.
  - `GapController`: extracts `gapActivity` + `loadGap(...)` logic with `Dispatchers.Main.immediate` bookmark cancellation, duplicate-click guard, IO execution, and Main callback delivery (exact `TimelineGapCompletionTest` contract).
  - `TimelineRawSource`: builds the single `Pager(...).flow.cachedIn(sourceScope)` wrapping `TimelinePageItem` -> `TimelineRecord.Cached` (via a thin `TimelineRecordPagingSource` adapter over `OffsetFromStartPagingSource` so **zero** `PagingData.map` runs!) or uncached `RemoteLoader` -> `TimelineRecord.Raw` (via `toTimelinePagingSource(ingestPipeline)` mapped inside the `PagingSource` itself — zero `PagingData.map`!). Wires `onBatchPersisted = { rows -> enricherHub.onBatchPersisted(rows, allowLongText) }` into both `TimelineRemoteMediator` and `PostContextRemoteMediator` so `PreTranslationEnricher` handles all post-commit pre-translation.
- In `SnapshotPagingState.kt`:
  - `AutoAdvanceTracker`: tracks pending auto-advance `(sourceGeneration, rawSize, sawLoading)` for remote appends; trips `noGrowthStopped` if `append` transitions `Loading -> NotLoading(endOfPaginationReached = false)` with unchanged `(sourceGeneration, rawSize)` and resets whenever `rawSize` or `sourceGeneration` changes or `refresh` starts.
  - `toPagingState(...)`: implements the exact `entries.isNotEmpty()` → `SnapshotSuccess`, `initialErrorOrNull() != null` → `Error`, `!isResolvedEmpty && !autoAdvanceStopped` → `Loading`, else `Empty` logic, plus `resolveRawAnchorIndex(presentedIndex)` and `awaitProcessedRefresh(...)`.

- [ ] **Step 4: Run tests and ktlint**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.presenter.pipeline.SnapshotPagingStateTest" --tests "dev.dimension.flare.common.PagingStateTest" --tests "dev.dimension.flare.common.PagingStatePublicationTest" :shared:ktlintCheck`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add shared/src/commonMain/kotlin/dev/dimension/flare/common/PagingState.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineRawSource.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/SnapshotPagingState.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/pipeline/SnapshotPagingStateTest.kt
git commit -m "feat(timeline): add TimelineRawSource and SnapshotPagingState with index mapping and auto-advance"
```

---

### Task 7: Migrate `TimelinePresenter` & `TimelinePagePresenter` onto the New Pipeline

**Files:**
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/home/TimelinePresenter.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/TimelinePagePresenter.kt`
- Test: All existing `TimelinePresenter*`, `TimelineIndexRestorationTest`, `TimelineGapCompletionTest`, `TimelineSharedCacheTest`, `TimelineInclusionTest`, `TimelinePluginWidgetPresenterTest`, `TimelinePageRefreshTest`

**Interfaces:**
- Consumes: `TimelineRawSource`, `TimelineContentPipeline`, `TimelinePipelineFactory`, `TimelineEnricherHub`, `GapController`, `SnapshotPagingState`, `AutoAdvanceTracker`, `SharedHomeCacheResolver`
- Produces:
  - Slimmed `TimelinePresenter` (~250–300 lines) keeping all public constructors, `open val loader`, `TimelinePresenterOptions`, `keepContextAnchor`, `transform`, and `final override fun body(): TimelineState`
  - `@Composable internal fun collectProcessedSnapshot(): Pair<ProcessedTimelineSnapshot, TimelinePagingController>` on `TimelinePresenter` (consumed by `ProfileMediaPresenter` in Task 8)

- [ ] **Step 1: Add a regression test in `TimelineIndexRestorationTest.kt` verifying large-prepend anchor retention when leading items are filtered (Review Focus #4)**

```kotlin
@Test
fun launchRefreshRetainsSavedPostWhenLeadingPostsAreFiltered() =
    largePrependRefresh(savedIndex = 5, launchRefresh = true, filterLeadingTwo = true)
```
Assert that even when items `0..1` are hidden by a keyword filter (shifting `savedPost` from raw index `5` to presented index `3`), launch refresh anchors to raw index `5` and retains `savedPost` across the 40-item prepend + Gap!

- [ ] **Step 2: Refactor `TimelinePresenter.kt` to compose `TimelineRawSource` + `TimelineContentPipeline` + `SnapshotPagingState`**

- Remove `translatedCachePager`, `cachePager`, `networkPager`, `loadGap`, `pendingAccessObserver`/`activeAccessObserver`, and all 4 stacked `cachedIn` + `PagingData.map`/`filter`/`bindPluginWidgets` calls from `TimelinePresenter`.
- Wire `TimelineRawSource` → `rawPagingItems = collectAsPagingItems()` → `snapshotFlow { RawPagingSnapshot(...) }` → `TimelineContentPipeline.process(...)` → `processedSnapshot`.
- Wire `AutoAdvanceTracker` inside a `LaunchedEffect` keyed on `processedSnapshot` (passing `restorationBlocking = reading?.isRestorationPending == true && !processedSnapshot.loadState.source.append.isEndOfList`) to trigger `rawPagingItems.prefetch(prefetchIndex)`.
- Wire `TimelineViewport.cacheChanged` using `processedSnapshot.entries.map { it.item.stableItemKey }`, `endOfCache = processedSnapshot.loadState.source.append.isEndOfList`, and map any returned prefetch index to `processedSnapshot.rawSnapshotRef.lastIndex`.
- Wire `ensureRefreshAnchor` using `processedSnapshot.resolveRawAnchorIndex(reading.positionIndex(presentedKeys))`.
- Wire `refresh()` to call `enricherHub.onRefreshRequested()` (clears plugin cooldowns) + `ensureRefreshAnchor` + `awaitProcessedRefresh` via `SnapshotPagingState.refreshSuspend()`.
- Keep `TimelinePagePresenter.kt` clean (optionally passing `keepContextAnchor` & `withoutRepliesOnPage` cleanly into `TimelinePresenter`).
- Temporarily leave `detailPagingFlow` in place until Task 8 migrates it cleanly.

- [ ] **Step 3: Run ALL timeline presenter & restoration tests + ktlint**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.presenter.TimelineIndexRestorationTest" --tests "dev.dimension.flare.ui.presenter.TimelineGapCompletionTest" --tests "dev.dimension.flare.ui.presenter.TimelineSharedCacheTest" --tests "dev.dimension.flare.ui.presenter.TimelineInclusionTest" --tests "dev.dimension.flare.ui.presenter.TimelinePluginWidgetPresenterTest" --tests "dev.dimension.flare.ui.presenter.TimelinePageRefreshTest" --tests "dev.dimension.flare.ui.presenter.home.TimelinePresenterBindingTest" --tests "dev.dimension.flare.ui.presenter.home.TimelinePresenterFilterTest" :shared:ktlintCheck`
Expected: PASS

- [ ] **Step 4: Commit**

```bash
git add shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/home/TimelinePresenter.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/TimelinePagePresenter.kt \
  shared/src/jvmTest/kotlin/dev/dimension/flare/ui/presenter/TimelineIndexRestorationTest.kt
git commit -m "refactor(timeline): migrate TimelinePresenter to TimelineRawSource and TimelineContentPipeline"
```

---

### Task 8: Unify `detailPagingFlow`, `StatusContextPresenter`, `ProfileMediaPresenter` & Retire Duplicated `PluginWidgetBinding`

**Files:**
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/TimelineDetailPaging.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/home/TimelinePresenter.kt` (remove `createDetailPager` and `detailPagingFlow`)
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/article/ArticlePresenter.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/gallery/GalleryDetailPresenter.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/manga/MangaDetailPresenter.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/status/StatusContextPresenter.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/profile/ProfileMediaPresenter.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/PluginWidgetBinding.kt`
- Modify: `shared/src/jvmTest/kotlin/dev/dimension/flare/ui/presenter/TimelinePluginWidgetPresenterTest.kt` (replace internal `bindPluginWidgets` / `rememberPluginWidgetBoundState` calls with `TimelineContentPipeline` tests per replace-don't-layer)

**Interfaces:**
- Consumes: `TimelineRawSource`, `TimelineContentPipeline`, `TimelinePipelineFactory`, `TimelinePipelineProfile`, `SnapshotPagingState`
- Produces:
  - `@Composable internal fun rememberDetailPagingState(loaderFlow: Flow<RemoteLoader<UiTimelineV2>>, profile: TimelinePipelineProfile = TimelinePipelineProfile.DetailList): PagingState<UiTimelineV2>`
  - `internal fun detailPagingFlow(loaderFactory: () -> RemoteLoader<UiTimelineV2>): Flow<PagingData<UiTimelineV2>>` (built directly on `TimelineRawSource` + translation stage for `articleCommentsFlow` test callers — zero throwaway `TimelinePresenter`)
  - `@Composable internal fun rememberBoundTimelineItems(current: UiState<UiTimelineV2>, header: ImmutableList<UiTimelineV2>, pipeline: TimelineContentPipeline): Pair<UiState<UiTimelineV2>, ImmutableList<UiTimelineV2>>` (thin Composable over `TimelineContentPipeline.observeItems(...)`)

- [ ] **Step 1: Implement `TimelineDetailPaging.kt` and migrate `ArticlePresenter`, `GalleryDetailPresenter`, `MangaDetailPresenter`**

- Move `detailPagingFlow` out of `TimelinePresenter.kt` into `TimelineDetailPaging.kt`, building directly on `TimelineDbPageCache` + `OffsetFromStartPagingSource` + `TimelineRemoteMediator(forceInitialRefresh = true)` + `TranslationDisplayOptions` (zero throwaway `TimelinePresenter`!), keeping `ArticlePresenterTest` and `PlatformTranslationServiceTest` 100% compatible.
- Update `ArticlePresenter`, `GalleryDetailPresenter`, and `MangaDetailPresenter` to use `rememberDetailPagingState(...)` (backed by `TimelineRawSource` + `TimelineContentPipeline(TimelinePipelineProfile.DetailList)` + `SnapshotPagingState`) in their `body()` while keeping `articleCommentsFlow(...)` intact for direct Flow test callers.

- [ ] **Step 2: Migrate `StatusContextPresenter` and `ProfileMediaPresenter`, and slim `PluginWidgetBinding.kt`**

- In `StatusContextPresenter.kt`: replace `rememberPluginWidgetBoundState(...)` calls with `TimelinePipelineFactory` + `TimelineContentPipeline.observeItems(...)` (`TimelinePipelineProfile.PluginOverlayOnly`), and route refresh cooldown clearing through `enricherHub.onRefreshRequested()`.
- In `ProfileMediaPresenter.kt`: replace `mediaTimelinePresenter.createPager(scope).map { data.flatMap { ... } }` with `val (snapshot, controller) = mediaTimelinePresenter.collectProcessedSnapshot()`, projecting `snapshot.entries` into `List<Pair<ProfileMedia, PresentedEntry>>` and wrapping in `PagingState.Success.SnapshotSuccess<ProfileMedia>` (preserving `controller.rawItems` prefetch at `entry.rawIndex`/`entry.maxCoveredRawIndex`, `controller.onItemAccessed(entry.item)`, `controller.refreshSuspend()`, and `controller.retry()`).
- In `PluginWidgetBinding.kt`: delete `Flow<PagingData<UiTimelineV2>>.bindPluginWidgets(...)` and `rememberPluginWidgetBoundState(...)`, leaving only the minimal pure post-extraction & bounded-attachment helpers (`submitPluginPosts`, `attachPluginWidgets`) shared by `PluginWidgetEnricher` and `PluginWidgetOverlayStage`.
- Update the 3 direct-helper unit tests in `TimelinePluginWidgetPresenterTest.kt` (`bindPluginWidgetsSubmitsInlineParents...`, `overlayUpdatesDoNotResubmitPagesLargerThanTheProcessorCache`, `rememberPluginWidgetBoundStatePassesThroughWhenServiceIsNull`) to exercise `TimelineContentPipeline` / `rememberBoundTimelineItems` directly (keeping all end-to-end presenter tests unchanged!).

- [ ] **Step 3: Run all affected presenter & translation tests + ktlint**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.presenter.TimelinePluginWidgetPresenterTest" --tests "dev.dimension.flare.ui.presenter.status.StatusContextPresenterTest" --tests "dev.dimension.flare.ui.presenter.article.ArticlePresenterTest" --tests "dev.dimension.flare.data.translation.PlatformTranslationServiceTest" --tests "dev.dimension.flare.ui.presenter.gallery.*" --tests "dev.dimension.flare.ui.presenter.manga.*" --tests "dev.dimension.flare.ui.presenter.profile.*" :shared:ktlintCheck`
Expected: PASS

- [ ] **Step 4: Commit**

```bash
git add -A shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/ \
  shared/src/jvmTest/kotlin/dev/dimension/flare/ui/presenter/TimelinePluginWidgetPresenterTest.kt
git commit -m "refactor(timeline): unify detailPagingFlow, StatusContextPresenter, and ProfileMediaPresenter on TimelineContentPipeline"
```

---

### Task 9: Full Multi-Platform Compile, Lint & Regression Verification

**Files:**
- Verify only (fix any cross-module/KMP/ktlint issues surfaced)

- [ ] **Step 1: Run full `:shared` ktlint and JVM test suite**

Run: `./gradlew :shared:ktlintCheck :shared:jvmTest`
Expected: BUILD SUCCESSFUL, 0 failures.

- [ ] **Step 2: Run cross-module & multiplatform compilation checks**

Run: `./gradlew :shared:compileCommonMainKotlinMetadata :shared:compileKotlinJvm :shared:compileKotlinWasmJs :feature:plugin:jvmTest :feature:subscription:jvmTest :social:xqt:jvmTest :desktopApp:compileKotlin`
Expected: BUILD SUCCESSFUL across all targets and downstream modules.

- [ ] **Step 3: Inspect `git diff --stat` against `master` and verify cleanliness**

Run: `git status -sb && git log --oneline master..HEAD`
Expected: Clean working tree, cohesive commit sequence, zero stray debug/temporary files.
