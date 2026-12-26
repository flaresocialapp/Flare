# Timeline Loading & Content Processing Pipeline Design

Date: 2026-12-26
Status: Approved

## 1. Intent & Why

Flare's `UiTimelineV2` loading stack has evolved organically into a tightly coupled tangle across `TimelineRemoteMediator` (824 lines), `MixedTimelinePageLoader` (526 lines), `PostContextRemoteMediator` (396 lines), `TimelinePresenter` (787 lines), `PluginWidgetBinding` (182 lines), and `StatusContextPresenter` (600 lines).

Today:
- **Sync & cache coordination is overloaded**: `TimelineRemoteMediator` merges four modes behind a tri-state `retainHistory: Boolean?` flag, delegates to a lazily resolved Home mediator created by instantiating throwaway `TimelinePresenter` instances for every Home tab, casts `loader is MixedRemoteMediator` in 9 places, and acts as an inheritance base class for `PostContextRemoteMediator`.
- **Content processing is fragmented across four inconsistent code paths**:
  1. Cached timelines run `collapseReplyChains` pre-DB, `PreTranslationService` post-commit via Room invalidation, and then 4 stacked `cachedIn` + 5 `PagingData.map`/`filter` passes in `TimelinePresenter` (translation + Gap callbacks → visibility filters + custom transform → plugin submission → plugin overlay).
  2. Uncached timelines (`networkPager`) skip reply collapsing and pre-translation, but run filters and plugin widgets.
  3. `detailPagingFlow` (Article, Gallery, Manga comments/recommendations) instantiates a throwaway `TimelinePresenter` to borrow `createDetailPager`, receiving only translation while skipping filters and plugin widgets.
  4. `StatusContextPresenter` cannot reuse the timeline processing pipeline for `current`/`header` items, forcing a duplicated Composable `rememberPluginWidgetBoundState` helper.
- **Adding new content processing features is painful and fragile**: because read-side processing is trapped inside AndroidX `PagingData<T>` flow operators, every new reactive overlay adds another `combine` + `cachedIn` layer, cross-item/window-level processing is impossible on the read side, and changes must be wired in 3–4 places (`TimelinePresenter`, `TimelineRemoteMediator`, `StatusContextPresenter`, `PluginWidgetBinding`).

**Goal of this refactor**: Untangle the loading pipeline's complexity and maintainability while establishing clean, first-class extension points for **all three kinds of content processing**:
1. **Async enrichment + reactive overlay** (e.g., pre-translation, plugin widgets, future AI summaries/tags/annotations).
2. **Synchronous per-item filtering & transformation** (e.g., keyword/tab-config/MXGA visibility filters, page-specific trimming, media proxy binding, Gap interaction binding).
3. **Batch / cross-item window transformations** (e.g., reply-chain collapsing, cross-item deduplication, future grouping/aggregation across adjacent items).

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals
- Separate the `UiTimelineV2` loading stack into three decoupled layers with explicit seams:
  1. **Source & Sync** (fetch, pre-persist ingest, cache sync strategies, post-commit enrichment hooks).
  2. **Raw Paging Window** (thin AndroidX Paging transport producing raw item snapshots + load states, with zero `PagingData.map`/`filter` chains and at most one `cachedIn`).
  3. **Paging-Independent Content Processing Pipeline** (operating directly on item lists/windows, supporting async enrichers, window/cross-item stages, overlays, filters, and item transforms).
- Decompose `TimelineRemoteMediator` into cohesive, single-responsibility sync strategies and decouple `PostContextRemoteMediator` and `MixedTimelinePageLoader` via narrow internal interfaces.
- Eliminate the fake-presenter scan in `retainedHomeMediator()` with a direct `SharedHomeCacheResolver`.
- Reuse the same `TimelineContentPipeline` across cached timelines, uncached timelines, `detailPagingFlow` callers, `TimelinePagePresenter`, `StatusContextPresenter` (list + `current`/`header`), and `ProfileMediaPresenter`.
- Make adding any future content processing stage (sync filter/transform, cross-item window stage, or async enricher + overlay) a single localized module registration without modifying `TimelinePresenter`, `TimelineRemoteMediator`, or `StatusContextPresenter`.

### Non-Goals
- Do **not** change public client-facing UI contracts (`PagingState<T>`, `TimelineState`, `TimelineReadingState`) or modify Android / iOS / Desktop / Web UI screens.
- Do **not** migrate or refactor non-timeline loading stacks (`Cacheable`, `PostHandler`, `UserHandler`, `DirectMessageHandler`, `ListHandler`, `ListMemberHandler`, `PluginMarketplacePresenter`).
- Do **not** change the `CacheDatabase` Room schema or require a DB version bump.
- Do **not** rewrite `social/*`, `feature/plugin`, or `feature/subscription` `RemoteLoader` implementations beyond preserving compatibility (dead internal-only traits like `ReportableRemoteLoader` may be removed).
- Do **not** change product behavior of `detailPagingFlow` unexpectedly: keep existing defaults per profile (e.g. detail comment/recommendation profiles explicitly configure which stages apply).

### Anti-Goals (Failure even if code compiles)
- **Regressing reading position restoration or scroll anchoring**: deep index restoration without network, large-prepend anchor retention on `peek()`-only clients (iOS), and fully-filtered-cache fallback must remain exact.
- **Reintroducing plugin LRU resubmission storms**: `overlayRevision` bumps must never resubmit posts to `TimelineProcessorService`, and filtered-out posts must never be submitted.
- **Stalling infinite scroll on heavily filtered/collapsed pages**: if a stage filters out or collapses an entire page (or tail of a page), pagination must still advance automatically.
- **Blocking the main thread on large snapshots**: processing a 500-item restored home timeline on a single-item overlay bump must run off-main and reuse memoized per-item results rather than recomputing every item from scratch.
- **Over-abstracting single-adapter seams**: do not invent generic frameworks or hypothetical ports where only one concrete adapter exists.

---

## 3. Constraints

1. **External UI Seam**: `PagingState<UiTimelineV2>`, `TimelineState`, `TimelineReadingState`, and `TimelinePresenter` public constructors/subclasses across `social/*` and `feature/*` must stay source-compatible.
2. **External Loader Seam**: `RemoteLoader<T>`, `CacheableRemoteLoader<T>`, `PostContextLoader`, `NotificationTimelineLoader`, and `ItemAccessObserver` stay compatible for all existing social/plugin/RSS modules.
3. **Database Schema**: `DbPagingTimeline`, `DbPagingKey`, `DbStatus`, `DbStatusReference`, `DbTimelineItemPresentationReference`, `DbTranslation`, and `TimelineDbPageCache` keep their existing schema and reader-first invalidation semantics.
4. **Thread Contracts**:
   - `TimelineGapCompletionTest` requires Gap activation (`onActivate`) to cancel pending startup bookmark synchronously on `Dispatchers.Main.immediate`, ignore duplicate in-flight activations, run DB/network work on `PlatformDispatchers.IO`, and deliver completion callbacks & `LoginExpiredException` notifications on `Dispatchers.Main`.
   - `PagingItems` collection and `PagingState` observation remain safe for Compose/Molecule on `Dispatchers.Main`.
5. **KMP Compatibility**: All code in `shared/src/commonMain` must compile across Android, JVM Desktop, iOS/macOS (Kotlin/Native), and WasmJS targets (respecting `@HiddenFromObjC` and Kotlin atomic/concurrency constraints).

---

## 4. Approaches Considered

### Approach 1: Keep Paging Flow Transforms, Split Mediator & Collapse `cachedIn` Layers
Split `TimelineRemoteMediator` into strategies, unify enrichers, and merge the 4 `cachedIn` + 5 `map/filter` passes in `TimelinePresenter` into a single combined `PagingData.filter`/`map` stage.
- **Trade-offs**: Lowest risk and smallest diff, but read-side processing remains constrained by AndroidX `PagingData`'s per-item stream model. Read-side cross-item/window transforms remain impossible, and non-paged surfaces (`StatusContextPresenter` header/current) still need separate duplicated binding helpers.

### Approach 2: Thin Paging Raw Snapshot + Paging-Independent `TimelineContentPipeline` *(Selected)*
Keep AndroidX `Pager` / `OffsetFromStartPagingSource` / `PagingItems` strictly as a raw pagination transport (1 `cachedIn`, zero `PagingData.map`/`filter`), decompose sync strategies cleanly on the write side, and move **all** content processing into a Paging-independent `TimelineContentPipeline` operating directly on `List<TimelineRecord>` snapshots, bridged back to `PagingState<UiTimelineV2>` with explicit `presentedIndex ↔ rawIndex` mapping.
- **Trade-offs**: Makes all three extension types (async enrichers, sync filters/transforms, window/cross-item stages) first-class citizens across every timeline and detail surface, eliminates 4 stacked `cachedIn` layers, preserves battle-tested DB cache/restoration/Gap mechanics, and cleanly decouples content processing if AndroidX Paging is ever replaced later. Requires disciplined `presentedIndex ↔ rawIndex` prefetch/anchor mapping and per-item memoization on snapshots.

### Approach 3: Replace AndroidX Paging Inside Timelines with a Custom `TimelineEngine`
Remove `Pager`, `RemoteMediator`, `PagingItems`, and `OffsetFromStartPagingSource` from timelines and build a custom window/state-machine engine behind `PagingState`.
- **Trade-offs**: Purest long-term engine (removes `PagingItems` refresh-completion workarounds and `PostContextRemoteMediator` shadow state), but carries high engineering cost and regression risk across four platforms for prefetching, cancellation, restoration, and large-prepend anchoring.

**Why Approach 2**: It places the architectural seam right where future extensions live (content processing), removes the biggest maintainability knots immediately, keeps regression risk bounded by retaining proven DB/restoration/Paging mechanics, and leaves the door cleanly open for Approach 3 later without touching any content-processing stage.

---

## 5. Architecture & Detailed Module Design

### 5.1 End-to-End Pipeline Overview

```
RemoteLoader<UiTimelineV2>
   │
   ▼
[1. Ingest & Sync Layer]  (shared/.../data/datasource/microblog/paging/)
   ├─ TimelineIngestPipeline (List<UiTimelineV2> -> List<UiTimelineV2>)
   │    └─ CollapseReplyChainsIngestStage (when loader.collapseReplyChains)
   ├─ Sync Strategies (for cached sources):
   │    ├─ StandardTimelineSyncStrategy (ordinary non-Home timelines)
   │    ├─ HomeTimelineSyncStrategy (retainHistory = false | true, with
   │    │    ReplaceHomeCacheWriter / RetainedHistoryGapWriter + MixedSyncSource seam)
   │    ├─ SharedHomeSyncDelegate (via SharedHomeCacheResolver)
   │    └─ PostContextRemoteMediator (standalone, no TimelineRemoteMediator inheritance)
   ├─ TimelineRemoteMediator (thin RemoteMediator adapter over strategies)
   └─ Enricher batch-persist hook (PreTranslationEnricher.onBatchPersisted)
   │
   ▼
[2. Raw Paging Transport]  (zero PagingData.map/filter, max 1 cachedIn)
   ├─ Cached:   Pager(OffsetFromStartPagingSource(TimelineDbPageLoader))
   │              -> PagingItems<TimelinePageItem>
   └─ Uncached: Pager(Ingest + Dedup RemoteLoader PagingSource)
                  -> PagingItems<UiTimelineV2>
   │   Bundles (rawSnapshot, combinedLoadStates, contextLoadStates, sourceGeneration)
   ▼
[3. TimelineContentPipeline]  (Paging-independent, shared/.../ui/presenter/pipeline/)
   Input: List<TimelineRecord> + PipelineProfile + Reactive Signals
   Ordered Stages (executed off-main with per-item memoization):
     Stage A — Base Materialization & Overlays (Translation + MediaProxy + Gap state)
     Stage B — Visibility Filters (Keyword, TabFilterConfig, MXGA, Gap policy; with AnchorGuard)
     Stage C — Window / Cross-Item Stages (List<IndexedTimelineItem> -> List<IndexedTimelineItem>)
     Stage D — Per-Item Presentation Transforms (e.g. withoutRepliesOnPage)
     Stage E — Enricher Submission & Reactive Overlay (visible-only submit on new items /
               processingRevision; overlay apply on overlayRevision — zero LRU resubmission)
   │
   ▼
[4. SnapshotPagingState Adapter & TimelinePresenter]
   ├─ SnapshotPagingState (implements PagingState.Success, maps presentedIndex <-> rawIndex)
   ├─ Auto-advance prefetch when filtered/collapsed window is empty or tail is filtered
   ├─ TimelineViewport integration (presented keys -> rawIndex for prefetch & refresh anchor)
   └─ Same TimelineContentPipeline reused by:
        • TimelinePresenter (cached, uncached, home, notifications, search, RSS, plugin)
        • TimelinePagePresenter
        • detailPagingFlow (Article / Gallery / Manga)
        • StatusContextPresenter (detail list + current/header items)
        • ProfileMediaPresenter
```

---

### 5.2 Layer 1: Source Contracts & Sync Decomposition

#### 5.2.1 Cleaning Up Loader Contracts (Without Breaking Platforms)
- **Remove dead code**: delete unused `ReportableRemoteLoader` interface and its dead check in `TimelineRemoteMediator`.
- **Separate internal mixed/sync fetch metadata from public `PagingResult`**:
  - Keep `PagingResult<T>`'s public `(data, nextKey, previousKey)` and `endOfPaginationReached` constructor untouched so zero `social/*`, `feature/plugin`, or `feature/subscription` files break.
  - Extract internal `MixedSyncSource` seam (implemented by `MixedRemoteMediator` / `MixedTimelinePageLoader`), returning an internal `SyncFetchResult` (`data`, `nextKey`, `previousKey`, `continuationFailure`, `sourceFailures`, `sourceHeads`, `refreshedSources`, `refreshedRecommendations`).
  - `MixedSyncSource` exposes the exact narrow operations `HomeTimelineSyncStrategy` needs:
    - `val ordersByTime: Boolean`
    - `suspend fun fetchPage(pageSize, request, options: MixedFetchOptions): SyncFetchResult`
    - `fun continuationIdentity(cursor: String): String`
    - `fun splitContinuation(nextKey: String?, boundarySources: Set<String>): Pair<String?, String?>`
    - `fun mergeTailContinuation(previous: String?, updates: String?, refreshedRecommendations: Set<String>, preserveRecommendations: Boolean): String?`
    - `fun drainPending(nextKey: String): SyncFetchResult`
    - `suspend fun sortId(item: UiTimelineV2): Long?` (absorbing single-adapter `SortIdProvider` so `SortIdProvider` can be deleted).
  - Result: **zero `is MixedRemoteMediator` casts** in the sync layer.
  - Note on `StatusSharePresenter`: remove its unreachable `result.continuationFailure` / `result.sourceFailures` checks (no share-replies loader ever sets them; errors throw directly).

#### 5.2.2 `TimelineIngestPipeline` (Pre-Persistence Batch Stage)
```kotlin
internal fun interface TimelineIngestStage {
    suspend fun process(
        items: List<UiTimelineV2>,
        context: TimelineIngestContext,
    ): List<UiTimelineV2>
}

internal data class TimelineIngestContext(
    val pagingKey: String?,
    val request: PagingRequest,
    val collapseReplyChains: Boolean,
)
```
- Built-in stage: `CollapseReplyChainsIngestStage` (moves `List<UiTimelineV2>.collapseReplyChains()` out of `TimelineRemoteMediator.kt` into its own focused file).
- Runs right after `loader.load(...)` for **both**:
  - Cached sync strategies (before `TimelinePagingMapper.toDb(...)`, preserving persisted `InlineParent` rows in SQLite).
  - Uncached `RemoteLoader.toTimelinePagingSource(...)` (passing `collapseReplyChains = false` by default unless opted in, keeping existing uncached behavior unchanged while giving uncached loaders access to future ingest stages).
- Future pre-persist batch stages (e.g., server-side entity normalization, ingest-time cross-item deduplication) register into `TimelineIngestPipeline`.

#### 5.2.3 Decomposing `TimelineRemoteMediator` into Focused Sync Strategies
Replace the 824-line god class with a clean strategy seam:
```kotlin
internal interface TimelineSyncStrategy {
    val pagingKey: String
    suspend fun initialize(): RemoteMediator.InitializeAction
    suspend fun load(loadType: LoadType, pageSize: Int): RemoteMediator.MediatorResult
}
```
Three concrete, cohesive strategies:
1. **`StandardTimelineSyncStrategy`** (strictly for ordinary non-Home cached timelines, `retainHistory == null` when not delegated to Home):
   - Handles replace-stale-rows on `REFRESH`, sortId shifting below min on `PREPEND` with rebase guard, and existing sortId preservation on `APPEND` duplicates.
   - Uses `TimelineIngestPipeline` before DB mapping and triggers `onBatchPersisted` after `database.connect {}` commits.
2. **`HomeTimelineSyncStrategy`** (handles both `retainHistory = false` and `retainHistory = true` Home timelines; exposes `GapLoader` when `retainHistory == true`):
   - Preserves **all** Home-level invariants tested by `TimelineGapTest` and `AccountRepository.clearHomeTimelinesForAccount` regardless of whether `rememberHomeTimelinePosition` is currently toggled on or off:
     - `HomeTimelineRefreshSessions` mutex serialization and `refreshedSources` recording (so turning `rememberHomeTimelinePosition` on later in the same session still honors once-per-process session state).
     - `DbPagingKey.accountKeys` and `sourceHeads` persistence via `dao.updatePage(...)` (required by `clearHomeTimelinesForAccount`, which queries `WHERE accountKeys != '[]'`).
     - Optimistic-concurrency commit guard (`dao.getPagingKeyMetadata(pagingKey) != before`) so concurrent account removal/clear safely aborts stale writes.
     - `MixedSyncSource.fetchPage(...)` (keeping identical paging frontiers between `retainHistory = false` and `retainHistory = true` on `Time` mixed timelines) and `cachedNextKey` frontier caching invalidated by `DbPagingKey` metadata changes (preserving direct cursor writer visibility).
   - Separates the write policy cleanly into two focused internal writers:
     - **`ReplaceHomeCacheWriter`** (`retainHistory == false`): replaces stale rows on `REFRESH`, preserves prepend/append sortIds cleanly.
     - **`RetainedHistoryGapWriter`** (`retainHistory == true`): owns `Gap` creation & compare-and-set `loadGap(gap, pageSize)`, `sourceHeads` boundary joining (`boundaryStatusId` & `hasJoinedSingleSourceGap`), and `savePreservingOrder()` fractional-rank rebalancing.
3. **`SharedHomeSyncDelegate`** + **`SharedHomeCacheResolver`**:
   - Replaces `TimelinePresenter.retainedHomeMediator()` (which previously instantiated full `TimelinePresenter`s via `TimelinePresenterFactory` and collected `home.loader.first()`).
   - `SharedHomeCacheResolver` resolves whether an ordinary cached timeline's `pagingKey` belongs to an active Home tab when `rememberHomeTimelinePosition` is enabled, directly via `SettingsRepository.homeTimelineTabs`, `AppDatabase.accountDao().allAccounts()`, `PlatformRegistry`, and `TimelineResolver.resolveLoader(tab)` / `TimelineResolver.accountKeys(tab)` — without touching `TimelinePresenterFactory`!
   - Delegates remote writes to `HomeTimelineSyncStrategy(retainHistory = true)` and handles the exact invariants tested by `TimelineSharedCacheTest`:
     - Lazy resolution on remote write only (cache reads never wait for it).
     - `supportPrepend = true` sources perform exactly one head request (`REFRESH` on delegated Home strategy, suppressing duplicate prepend).
     - Missing accounts or broken Home loaders never block resolving another shared source; deleting a pending account cancels its wait.
     - Ordinary entry still gets `reading = null`.
4. **`TimelineRemoteMediator`** becomes a thin ~100-line `BaseRemoteMediator` adapter wrapping a `TimelineSyncStrategy`, exposing `loadGap(...)` when backed by a `GapLoader`. Keeping its constructor signature (or thin factory overload) preserves compatibility with the 2,477-line `TimelineGapTest` suite while all internals live in the clean strategy modules.
5. **`PostContextRemoteMediator`** stands completely alone:
   - Extends `BaseRemoteMediator<OffsetFromStartPagingKey, TimelinePageItem>` directly (no longer subclasses `TimelineRemoteMediator`).
   - Composes `TimelineIngestPipeline` + `onBatchPersisted` callback directly.
   - Keeps its battle-tested bidirectional refresh/prepend/append + per-side retry + `migrateInlineParents` logic intact, completely isolated from timeline sync code.

---

### 5.3 Layer 2: Thin Raw Paging Transport

Remove **all** `PagingData.map`, `PagingData.filter`, `bindPluginWidgets`, and stacked `cachedIn` operators from `TimelinePresenter`.

A focused internal module **`TimelineRawSource`** produces a single raw paging stream per active loader:
- **Cached loader** (`CacheableRemoteLoader`):
  - `Pager(config = offsetPagingConfig, remoteMediator = ..., pagingSourceFactory = { OffsetFromStartPagingSource(TimelineDbPageLoader(...)) }).flow.cachedIn(sourceScope)`
  - Emits `PagingData<TimelinePageItem>` (zero transforms on `PagingData`).
  - Wraps the `RemoteMediator` with `ViewportRestoringRemoteMediator` (a small named class, replacing the anonymous object in `TimelinePresenter`) only when `reading != null`, gating `load()` on `reading.awaitRestoration()` and checking `pageCache.hasCurrentWindowChanged(...)` after `REFRESH`.
- **Uncached loader** (`RemoteLoader`):
  - `Pager(config = pagingConfig, pagingSourceFactory = { loader.toTimelinePagingSource(ingestPipeline) }).flow.cachedIn(sourceScope)`
  - Emits `PagingData<UiTimelineV2>` (zero transforms on `PagingData`).
- **Unsupported loader** (`NotSupportRemoteLoader`):
  - Emits `PagingData.emptyFlow(isError = false)`.

`TimelineRawSource` collects into `PagingItems<TimelineRecord>` (wrapping `TimelinePageItem` as `TimelineRecord.Cached` or `UiTimelineV2` as `TimelineRecord.Raw` — or two typed collectors unified into one `RawPagingSnapshot`):
```kotlin
internal sealed interface TimelineRecord {
    val stableKey: String
    val cacheToken: Any

    data class Cached(val pageItem: TimelinePageItem) : TimelineRecord {
        override val stableKey: String get() = pageItem.baseItem.stableItemKey
        override val cacheToken: Any get() = pageItem.identity
    }

    data class Raw(val item: UiTimelineV2) : TimelineRecord {
        override val stableKey: String get() = item.stableItemKey
        override val cacheToken: Any get() = item
    }
}

internal data class RawPagingSnapshot(
    val sourceGeneration: Long,
    val items: ItemSnapshotList<TimelineRecord>,
    val loadState: CombinedLoadStates,
    val contextLoadStates: LoadStates? = null,
)
```
**Key synchronization invariant**: `RawPagingSnapshot` captures `items`, `loadState`, `contextLoadStates`, and `sourceGeneration` together at one point in time. Downstream `TimelineContentPipeline` transforms a `RawPagingSnapshot` atomically into a `ProcessedTimelineSnapshot` carrying the **same** `loadState` and `sourceGeneration`, guaranteeing UI never observes mismatched items and load states across frames.

---

### 5.4 Layer 3: Paging-Independent `TimelineContentPipeline`

This is the core extensible centerpiece of the refactor. It has **zero dependency on AndroidX `PagingData` or `Pager`**.

#### 5.4.1 Core Abstractions (Small Interfaces, High Depth)

##### 1. `TimelineContentStage` (Synchronous Presentation Stages — All 3 Modes)
Stages run inside a single ordered pipeline over an indexed list of items (`IndexedTimelineItem`), preserving each output item's origin in the raw snapshot (`rawIndex`, `coveredRawRange`):
```kotlin
internal data class IndexedTimelineItem(
    val item: UiTimelineV2,
    val rawIndex: Int,
    val maxCoveredRawIndex: Int = rawIndex,
    val recordToken: Any,
)
```
There are three composable stage shapes under a closed `sealed interface TimelineStage` (so the pipeline runner can optimize memoization per stage kind!):
1. **`TimelineItemStage`** (per-item overlay or transform: `(IndexedTimelineItem, StageInput) -> UiTimelineV2`):
   - Automatically memoized per `(recordToken, stageInputToken)` by the pipeline engine!
   - Built-in adapters:
     - `TranslationMaterializeStage`: resolves `TimelineRecord.Cached` via `pageItem.toUi(translationOptions)` (which already applies `DbTranslation` + `bindMediaProxy()` and caches internally) and passes `TimelineRecord.Raw` through.
     - `GapInteractionStage`: binds `loading`, `failed`, and `onActivate` onto `UiTimelineV2.Gap` items from `gapActivity` + `GapController`.
     - `PluginWidgetOverlayStage`: attaches bounded plugin widget cards (`attachPluginWidgets`, max 8 per post) keyed by `overlayRevision` — **never submits posts**.
     - `CustomItemTransformStage`: adapts page-specific transforms like `TimelinePagePresenter.withoutRepliesOnPage(page)` or `TimelinePresenterOptions.transform` (skipping `Gap` items).
2. **`TimelineFilterStage`** (per-item visibility predicate: `(UiTimelineV2, StageInput) -> Boolean`):
   - Respects an explicit `AnchorGuard` (`keepContextAnchor(item): Boolean`): anchored focal items bypass user visibility filters (e.g. `TimelinePagePresenter` keeping a muted focal comment while filtering its replies, `StatusContextPresenter` keeping the focal post).
   - Built-in adapters:
     - `VisibilityFilterStage`: wraps `TimelineVisibility` (keyword filters, tab `TimelineFilterConfig`, MXGA snapshot; always allows `UiTimelineV2.Gap`).
     - `GapPolicyFilterStage`: hides `UiTimelineV2.Gap` when `rememberHomeTimelinePosition` is disabled (even for anchored items? No, Gaps are never focal anchors).
3. **`TimelineWindowStage`** (cross-item / window-level transform: `(List<IndexedTimelineItem>, StageInput) -> List<IndexedTimelineItem>`):
   - Sees the **entire post-filter window** with full neighbor context!
   - Responsible for preserving accurate `rawIndex` (anchor row) and `maxCoveredRawIndex` (highest raw index absorbed into a group/collapsed item) so scroll anchoring and prefetching remain exact.
   - Built-in hook ready for dynamic cross-item deduplication, dynamic reply-chain collapsing, or future author/topic grouping/aggregation.

Every stage declares its reactive input cleanly via a `Flow<Any>` (or `StateFlow`) combined once by the pipeline runner — **no per-stage `PagingData.combine` or `cachedIn`**.

##### 2. `TimelineEnricher` (Async Enrichment & Side-Effect Lifecycle)
Unifies all asynchronous background processors and access observers under one lifecycle contract:
```kotlin
internal interface TimelineEnricher {
    /** Triggers re-submission of currently visible items when config/grants change (NOT when overlay data arrives). */
    val submissionRevision: Flow<Long> get() = emptyFlow()

    /** Called strictly AFTER cache write transaction commits (DB-backed enrichers like PreTranslation). */
    fun onBatchPersisted(items: List<DbPagingTimelineWithStatus>, allowLongText: Boolean) {}

    /** Called when visible (post-filter) items enter the processed window or submissionRevision bumps. */
    fun onVisibleItems(items: List<UiTimelineV2>) {}

    /** Called when UI accesses a specific item via PagingState.get(index) (LRU resubmit, seen tracking). */
    fun onItemAccessed(item: UiTimelineV2) {}

    /** Called when the user initiates pull-to-refresh (e.g. clear transient failure cooldowns). */
    fun onRefreshRequested() {}
}
```
Built-in enricher adapters:
1. **`PreTranslationEnricher`**: implements `onBatchPersisted` → `preTranslationService.enqueueStatuses(statuses, allowLongText)`. Results flow back reactively through Room `DbTranslation` invalidation → `TimelineDbPageCache` → `TranslationMaterializeStage`.
2. **`PluginWidgetEnricher`**: wraps `TimelineProcessorService?`:
   - `submissionRevision` = `service.processingRevision`
   - `onVisibleItems(items)` = submits only newly visible items (tracked per `sourceGeneration` + `processingRevision` set of submitted entity keys so `overlayRevision` bumps or unrelated state updates **never** resubmit 1,025+ items and trigger LRU eviction storms!).
   - `onItemAccessed(item)` = `item.submitPluginPosts(service)` (recovers items evicted from processor's LRU when scrolled back into view).
   - `onRefreshRequested()` = `service.clearFailureCooldowns()`.
   - Paired with `PluginWidgetOverlayStage` (reads `service.overlayRevision` + `service.widgetsForPost(post)`).
3. **`ItemAccessObserverEnricher`**: bridges `ItemAccessObserver` (e.g. `XQTSeenTweetTracker` on Home/Featured/Tag/Mixed timelines):
   - Tracks `pendingObserver` → activated strictly when `PagingItems.onRefreshPresented` fires and cleared immediately when source switches (preserving `timelinePresenterForwardsItemAccessToObserverWithoutPluginServiceAndStopsOnSwitch`!).
   - `onItemAccessed(item)` forwards to the active observer.

#### 5.4.2 Deterministic Stage Ordering & Execution Model

For every `RawPagingSnapshot` + reactive stage signal emission, `TimelineContentPipeline` runs on `PlatformDispatchers.Default` (conflated via `flatMapLatest`/`collectLatest` so rapid bursts drop stale work; empty raw snapshots short-circuit synchronously without background hop) in this exact, documented order:

1. **Materialize & Base Overlay (`TranslationMaterializeStage`, `GapInteractionStage`)**:
   - Turns `TimelineRecord` into base `UiTimelineV2` with translation + media proxy + Gap callbacks.
   - *Why first*: keyword filters check `searchText`, and `TimelinePageItem.toUi()` is already cached per `(identity, translationOptions)`.
2. **Visibility Filters (`VisibilityFilterStage`, `GapPolicyFilterStage`)** with `AnchorGuard`:
   - Removes hidden items *before* window stages and *before* async enricher submission.
   - *Preserves invariant*: filtered-out posts are NEVER submitted to `TimelineProcessorService` (`TimelinePluginWidgetPresenterTest`).
3. **Window / Cross-Item Stages (`TimelineWindowStage` list)**:
   - Operates on the visible `List<IndexedTimelineItem>` in order.
4. **Per-Item Presentation Transforms (`CustomItemTransformStage` list)**:
   - E.g. `TimelinePagePresenter.withoutRepliesOnPage(page)` (skips `Gap` items).
5. **Enricher Submission (`onVisibleItems`)**:
   - Runs **only** for items whose `(entityKey, processingRevision)` has not yet been submitted in the current `sourceGeneration`!
   - Overlay-only bumps (`overlayRevision`, `gapActivity`) **skip submission completely** — guaranteeing zero LRU resubmission storms.
6. **Reactive Overlays (`PluginWidgetOverlayStage` and future enricher overlay stages)**:
   - Applies cached/in-memory overlay results (`attachPluginWidgets`, future AI summary cards, badges) with per-item memoization: if an item's `recordToken` and overlay output reference are unchanged, reuses the exact prior `UiTimelineV2` instance (preserving Compose/SwiftUI structural/referential stability!).

#### 5.4.3 Pipeline Profiles (Explicit Configuration per Surface)
Instead of implicit `if (isDetailList)` flags or throwaway `TimelinePresenter` instances, each caller constructs/selects a clear `TimelinePipelineProfile`:

| Surface | Materialize/Translation | Gap | Visibility Filters (Keyword/Tab/MXGA) | Window Stages | Custom Item Transform | Plugin Widgets | Access Observer |
|---|---|---|---|---|---|---|---|
| **Home / Ordinary / Search / Notification Timeline** | Yes (cached) | Home w/ rememberPos | Yes | Registered stages | `options.transform` | Yes | Yes |
| **`TimelinePagePresenter`** | Yes (`allowLongText=true`) | No | Yes (with `keepContextAnchor`) | Registered stages | `withoutRepliesOnPage` | Yes | Yes |
| **`StatusContextPresenter` (list)** | Yes (`allowLongText=true`) | No | Yes (with `keepContextAnchor`) | Registered stages | None | Yes | Yes |
| **`StatusContextPresenter` (`current` + `header`)** | Already handled by `PostHandler`/context | No | No (focal + parents always shown) | None | None | **Yes — reuses `TimelineContentPipeline.processSingleList()`!** | No |
| **`detailPagingFlow` (Article / Gallery / Manga)** | Yes (`allowLongText=true`) | No | No (preserves current behavior; opt-in via profile!) | None (opt-in) | None | **Opt-in / configurable via profile** (default off unless enabled, preserving current behavior cleanly without fake `TimelinePresenter`) | No |

*Builder note on `StatusContextPresenter`*: Replacing `rememberPluginWidgetBoundState` with `TimelineContentPipeline.observeItems(itemsFlow, profile = PluginOverlayOnly)` (or a thin Composable wrapper over the same `PluginWidgetEnricher` + `PluginWidgetOverlayStage` core) guarantees `current`, `header`, and `listState` share ONE single implementation of plugin widget submission, 8-card capping, `processingRevision` resubmission, `overlayRevision` attachment, and `clearFailureCooldowns` on refresh!

### 5.4.4 Module & Registration Boundary (`:shared`-Internal Factory)
- **Decision (confirmed with user)**: `TimelineStage`, `TimelineEnricher`, `TimelineIngestStage`, `TimelineContentPipeline`, and `TimelinePipelineFactory` stay **`internal` to `:shared`**.
- Feature modules (`:feature:plugin`, `:feature:agent`, etc.) follow Flare's existing service-port convention (like `TimelineProcessorService`): they implement a narrow public service interface declared in `:shared` and bind it in their own Koin module.
- All stage/enricher ordering and profile wiring lives in one central, explicit registry (`TimelinePipelineFactory` inside `:shared`), keeping global stage-order invariants (materialize → filter → window → item transform → visible-only enricher submission → reactive overlay) transparent in a single file and keeping `:feature:plugin`, app DI, and Koin test harnesses clean.

---

### 5.5 Layer 4: `SnapshotPagingState`, Index Mapping & Viewport Integration

#### 5.5.1 `PresentedEntry` & `presentedIndex ↔ rawIndex` Mapping
Each item emitted by `TimelineContentPipeline` carries:
```kotlin
internal data class PresentedEntry(
    val item: UiTimelineV2,
    val rawIndex: Int,            // exact origin row in raw PagingItems snapshot (for anchor / getRefreshKey)
    val maxCoveredRawIndex: Int,  // highest raw row represented or skipped up to the next visible item (for prefetch)
)
```
After stages complete on a `RawPagingSnapshot` of size `rawCount`, we finalize `maxCoveredRawIndex` for each `PresentedEntry`:
- For entry `i < lastIndex`: `maxCoveredRawIndex = maxOf(entry.maxCoveredRawIndex, entries[i + 1].rawIndex - 1)`.
- For the last entry `i == lastIndex`: `maxCoveredRawIndex = rawCount - 1`.

**Why this guarantees rock-solid pagination & anchoring:**
1. **Prefetch on `get(presentedIndex)`**:
   - Only fires hints if `rawSnapshot === rawPagingItems.itemSnapshotList` (same stale-snapshot guard as existing `PagingSuccess`).
   - Calls `rawPagingItems[entry.rawIndex]` (sets accurate AndroidX Paging `anchorPosition`).
   - If `entry.maxCoveredRawIndex > entry.rawIndex` (e.g., trailing items were filtered out or collapsed into this entry) or `presentedIndex >= entries.lastIndex - prefetchDistance`, ALSO calls `rawPagingItems.prefetch(entry.maxCoveredRawIndex)` so AndroidX Paging triggers the next page load even when 19 of 20 items were filtered out!
   - Invokes `enricherHub.onItemAccessed(entry.item)`.
2. **Auto-advance on completely filtered pages (matching existing `PagingData.filter` semantics without deadlocks)**:
   - Remember `PagingSnapshot.isResolvedEmpty()` requires **both** `source.append.isEndOfList` and combined `append.isEndOfList` (`mediator?.append` also finished).
   - Therefore, while `entries.isEmpty()` and `rawSnapshot.isNotEmpty()`:
     - Keep feeding `TimelineViewport.cacheChanged(keys = emptyList(), endOfCache = loadState.source.append.isEndOfList)` using **local** `source.append.isEndOfList` so restoration unblocks as soon as local cache is exhausted (`TimelineIndexRestorationTest.fullyFilteredCacheDoesNotLeaveRestorationWaitingForever`).
     - Trigger `rawPagingItems.prefetch(rawSnapshot.lastIndex)` whenever **either** `!loadState.source.append.isEndOfList` **or** `!loadState.append.isEndOfList` (provided neither `source.append` nor `append` is currently `Loading` or `Error`, and restoration is not currently blocking remote loads).
     - **No-growth safety guard *(design call)***: Track the `(sourceGeneration, rawSnapshot.size)` at which an auto-advance prefetch was issued for a remote append. If `loadState.append` transitions `Loading -> NotLoading(endOfPaginationReached = false)` without `rawSnapshot` growing or changing (e.g., remote returned only duplicate/already-cached rows that all got filtered out), stop auto-advancing and treat the window as `PagingState.Empty` rather than spinning indefinitely. Otherwise, follow existing `PagingData.filter` behavior (advance until an item passes, an error occurs, or `append.isEndOfList` reaches `true`).
   - While auto-advance is still pending (`!isResolvedEmpty(presentedCount = 0, loadStates)`), `SnapshotPagingState` emits `PagingState.Loading()`; once both `source.append.isEndOfList` and `append.isEndOfList` are `true` (or the no-growth guard trips) with `entries.isEmpty()`, emit `PagingState.Empty`.
3. **Refresh Anchor Relocation (`ensureRefreshAnchor`)**:
   - `TimelineViewport.positionIndex(presentedKeys)` returns `presentedIndex`.
   - We map `presentedIndex -> entries[presentedIndex].rawIndex` and pass that exact `rawIndex` to `rawPagingItems.ensureRefreshAnchor(preferAnchor)`.
   - Thus `OffsetFromStartPagingSource.getRefreshKey` resolves the exact DB row `identity.timelineId`, preserving `largePrependRefresh` even on `peek()`-only iOS clients!
4. **Refresh Completion (`refreshSuspend`)**:
   - `rawPagingItems.refreshSuspend()` awaits Paging's `Refresh` presentation, AND `SnapshotPagingState.refreshSuspend()` additionally awaits the `TimelineContentPipeline` emitting the processed snapshot for that refreshed `rawSnapshot` generation so callers awaiting `refresh()` immediately see the processed items!

#### 5.5.2 Slimming `TimelinePresenter` & Unifying Callers
- **`TimelinePresenter`** (~250–300 lines, down from 787):
  - Composes: `TimelineRawSource` + `TimelineContentPipeline` + `TimelineEnricherHub` + `TimelineViewport` + `GapController` + `SnapshotPagingState`.
  - Keeps its public `open class` constructors, `loader`, `TimelinePresenterOptions`, `body(): TimelineState`, and `TimelineState` / `TimelineReadingState` unchanged so all 20+ subclasses across `social/*` and `feature/*` continue compiling without edits.
  - Exposes a clean internal `processedSnapshotFlow(scope)` for `ProfileMediaPresenter` (instead of leaking raw `createPager(scope)`), so `ProfileMediaPresenter` transforms the already-processed `ProcessedTimelineSnapshot` into `PagingState<ProfileMedia>` without losing access hooks or creating an extra `PagingData.flatMap` pass.
- **`detailPagingFlow`** (`ArticlePresenter`, `GalleryDetailPresenter`, `MangaDetailPresenter`):
  - Replaced with a dedicated `TimelineDetailPaging` helper that builds `TimelineRawSource` + `TimelineContentPipeline(DetailProfile)` directly — **no throwaway `TimelinePresenter` instantiation**, and can expose `PagingState<UiTimelineV2>` or `Flow<PagingData<UiTimelineV2>>` cleanly without coupling to `TimelinePresenter`.
- **`MixedTimelinePresenter` / `SystemHomeMixedTimelinePresenter` / `TimelineResolver`**:
  - Consolidate `MixedRemoteMediator` construction through `MixedTimelineLoaderFactory.create(...)` (removing duplicated `MixedRemoteMediator(...)` construction in `MixedTimelinePresenter.kt`).

---

## 6. How Future Content Processing Extensions Plug In

To validate extensibility, here is the exact footprint of adding each of the three future extension types:

1. **Adding an Async Enricher + Reactive Overlay (e.g., AI Post Summary Card from `:feature:agent`)**:
   - Declare a narrow service port in `:shared` (like `TimelineProcessorService`) and implement/bind it in `:feature:agent`.
   - Implement thin `AiSummaryEnricher : TimelineEnricher` (`onVisibleItems` enqueues visible posts, `onRefreshRequested` clears retry cooldown, `submissionRevision` bumps when user enables AI summary) and `AiSummaryOverlayStage : TimelineItemStage` (observes `overlayRevision` and attaches summary card onto matching posts) inside `:shared`.
   - Register both in one place in `TimelinePipelineFactory`.
   - **Zero edits** to `TimelinePresenter`, `TimelineRemoteMediator`, `StatusContextPresenter`, `TimelinePagePresenter`, `PagingItems`, or any platform UI.

2. **Adding a Synchronous Filter or Item Transform (e.g., "Hide AI-generated media" or "Normalize link cards")**:
   - Implement `TimelineFilterStage` or `TimelineItemStage` with its settings Flow.
   - Register it in `TimelinePipelineFactory`.
   - Automatically works across cached timelines, uncached timelines, and any profile that includes that stage group.

3. **Adding a Cross-Item / Window Transform (e.g., "Collapse consecutive posts by same author" or "Cross-page repost deduplication")**:
   - Implement `TimelineWindowStage`: receives `List<IndexedTimelineItem>` (already translated & filtered), merges/collapses entries while setting `maxCoveredRawIndex = group.maxOf { it.maxCoveredRawIndex }`, and returns the compacted list.
   - Register it in `TimelinePipelineFactory`.
   - Prefetching, `TimelineViewport` restoration, and `PagingState` anchoring work automatically via `PresentedEntry`.

---

## 7. What's Left to the Builder

- Exact package & file organization under `shared/src/commonMain/kotlin/dev/dimension/flare/data/datasource/microblog/paging/` and `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/pipeline/` (or `.../home/`).
- Memoization cache implementation details inside `TimelineContentPipeline` (e.g., `HashMap<Any, MemoizedStageResult>` bounded to the active snapshot so evicted rows don't leak memory).
- Exact Kotlin/Native `@HiddenFromObjC` annotations and visibility modifiers (`internal` vs `public`).
- Incremental commit sequencing in the implementation plan (e.g., Phase 1: sync strategy & ingest decomposition → Phase 2: `TimelineContentPipeline` & `SnapshotPagingState` → Phase 3: `TimelinePresenter` / `detailPagingFlow` / `StatusContextPresenter` / `ProfileMediaPresenter` migration & cleanup).
- Whether `detailPagingFlow` callers (`ArticlePresenter`, `GalleryDetailPresenter`, `MangaDetailPresenter`) stay on a `TimelineDetailPaging` `Flow` adapter or directly consume `collectTimelinePagingState(...)` — builder may pick whichever keeps caller diffs smallest and cleanest while eliminating the dummy `TimelinePresenter`.

---

## 8. Verification Strategy

1. **Preserve & pass all existing loading pipeline regression tests**:
   - `TimelineGapTest` (2,477 lines — sync, Gap, mixed continuations, direct cursor writes)
   - `TimelineRemoteMediatorAppendTest`, `TimelineColdLoadAndKeysetTest`, `TimelineDbPageLoaderTransactionTest`, `TimelineStartupTest`
   - `MixedRemoteMediatorTest`, `MixedTimelinePageLoaderTest`, `PostContextRemoteMediatorTest`
   - `TimelineSharedCacheTest`, `TimelineIndexRestorationTest`, `TimelineGapCompletionTest`, `TimelineInclusionTest`
   - `TimelinePluginWidgetPresenterTest` (1,122 lines — filter-before-submit, zero LRU resubmission on overlay bump, revisit resubmit, cooldown clear, StatusContext all 3 modes, ItemAccessObserver handoff)
   - `TimelinePresenterBindingTest`, `TimelinePresenterFilterTest`, `StatusContextPresenterTest`, `PagingStateTest`, `PagingStatePublicationTest`, `OffsetFromStartPagingSourceTest`
2. **Add new seam-level unit & integration tests**:
   - `TimelineContentPipelineTest`: stage ordering, anchor guard bypassing visibility filters, filter-before-enricher-submit invariant, memoization stability (untouched items keep reference identity on single-item overlay bump), window-stage cross-item collapsing with `rawIndex` / `maxCoveredRawIndex` preservation.
   - `SnapshotPagingStateTest`: `presentedIndex ↔ rawIndex` prefetch mapping when tail items are filtered/collapsed, auto-advance when an entire page is filtered out, `isResolvedEmpty` transition, `refreshSuspend` waiting for processed snapshot generation.
   - `SharedHomeCacheResolverTest`: direct Home tab cache matching without `TimelinePresenterFactory`, broken/missing account isolation.
   - `TimelineIngestPipelineTest`: composable pre-persist batch stages + `CollapseReplyChainsIngestStage`.
