# TimelinePage Display Mode Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Allow plugins to specify `"List"` or `"Grid"` display mode on `NavigationTargetV1.TimelinePage` so manga tags (and other gallery-oriented temporary timeline pages) open directly in native Gallery waterfall mode across Android, Desktop, iOS, and macOS.

**Architecture:** Reuse the existing `TimelineDisplayV1` (`List` / `Grid`) wire enum on `NavigationTargetV1.TimelinePage`, map it into a new trailing default field `display: TimelinePageDisplay = TimelinePageDisplay.List` on `DeeplinkRoute.Timeline.Page`, centralize display resolution (`allowsGalleryMode(page)` and `appearance(base, page)`) in `TimelinePagePresenter`, and wire all four native `TimelinePageScreen` implementations to their existing gallery views when `allowsGalleryMode` is true.

**Tech Stack:** Kotlin Multiplatform (`kotlinx.serialization` JSON & ProtoBuf), Jetpack Compose (`compose-ui`, Android, Desktop), SwiftUI / UIKit (iOS, macOS, XcodeGen), Node.js / TypeScript (`feature/plugin/sdk`).

**Spec:** `docs/superpowers/specs/2026-12-26-timeline-page-display-design.md`

## Global Constraints

- `TimelinePageDisplay` MUST be a top-level `@Serializable public enum class` in `dev.dimension.flare.ui.route` with fixed ordinal order `List` (0), `Grid` (1).
- `display: TimelinePageDisplay = TimelinePageDisplay.List` MUST be appended as the final (9th) property of `DeeplinkRoute.Timeline.Page` (after `detailStatusKey`) so legacy 8-field ProtoBuf deeplinks cached in `CacheDatabase` decode as `TimelinePageDisplay.List` without bumping `CACHE_DATABASE_VERSION`.
- `NavigationTargetV1.TimelinePage` MUST add `val display: TimelineDisplayV1 = TimelineDisplayV1.List` using the existing `"List"` / `"Grid"` wire names (`PluginJsonV1` strict deserialization rejects invalid values).
- `TimelinePagePresenter.Companion` MUST replace the 1-arg `appearance(base)` with `allowsGalleryMode(page)` and `appearance(base, page)` and update all four platform call sites (Android, Desktop, iOS, macOS).
- When `page.display == TimelinePageDisplay.List`, `allowsGalleryMode(page)` MUST be `false` so reply/list pages never render in Gallery mode even if the user's global `TimelineDisplayMode` is `Gallery`.
- Do NOT add page-level `showGalleryContent` overrides or in-page display switcher UI; preserve existing `GalleryContentDisplay` / `showGalleryContent` resolution.
- Keep `shared` WasmJS compilation passing cleanly.

## Review Focus

1. **Legacy 8-field ProtoBuf deeplink cached in `CacheDatabase` (no field 9 `display`)** — must decode to `DeeplinkRoute.Timeline.Page` with `display == TimelinePageDisplay.List` without error (pinned in Task 1, `DeeplinkRouteTest`).
2. **User global `TimelineDisplayMode == Gallery` when opening a `List` / reply `TimelinePage`** — must stay single-column list/card (`allowsGalleryMode == false`) and never enter Gallery waterfall (pinned in Task 1 `TimelinePageRefreshTest`, Task 3 `TimelinePageScreenTest`, Task 4 iOS/macOS tests).
3. **User global `TimelineDisplayMode == Plain` or `Card` (with custom `galleryContentDisplay`, `showMedia`, `expandContentWarning`) when opening a `Grid` manga tag `TimelinePage`** — must switch to `TimelineDisplayMode.Gallery` with `allowsGalleryMode == true` while preserving all non-mode appearance settings (pinned in Task 1 `TimelinePageRefreshTest`, Task 3 `TimelinePageScreenTest`, Task 4 iOS/macOS tests).
4. **Plugin sends omitted `display`, `"List"`, `"Grid"`, invalid `"gallery"` / `null`, or lacks `timelinePage` capability on a `Grid` `MangaTagV1.target`** — omitted/`"List"` map to `List`, `"Grid"` maps to `Grid`, invalid values throw `SerializationException` under `PluginJsonV1`, and missing capability degrades to `ClickEvent.Noop` (pinned in Task 2 `PluginWireMapperV1Test` & `PluginDetailCapabilityTest`).
5. **Reply deduplication (`withoutRepliesOnPage`) and route identity separation** — `withoutRepliesOnPage` still strips matching reply previews, while two `DeeplinkRoute.Timeline.Page` values differing only in `display` compare unequal and produce distinct `toString()` keys so presenter/navigation caches do not collide (pinned in Task 1 `DeeplinkRouteTest` & `TimelinePageRefreshTest`).

---

### Task 1: Shared Route Model & Presenter Display Resolution (`shared`)

**Files:**
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/route/DeeplinkRoute.kt:30-45`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/TimelinePagePresenter.kt:100-112`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/ui/route/DeeplinkRouteTest.kt`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/TimelinePageRefreshTest.kt`

**Interfaces:**
- Produces:
  - `dev.dimension.flare.ui.route.TimelinePageDisplay` (`List`, `Grid`)
  - `DeeplinkRoute.Timeline.Page(..., val display: TimelinePageDisplay = TimelinePageDisplay.List)`
  - `TimelinePagePresenter.Companion.allowsGalleryMode(page: DeeplinkRoute.Timeline.Page): Boolean`
  - `TimelinePagePresenter.Companion.appearance(base: TimelineAppearance, page: DeeplinkRoute.Timeline.Page): TimelineAppearance`

- [ ] **Step 1: Write failing tests in `DeeplinkRouteTest.kt` and `TimelinePageRefreshTest.kt`**

In `shared/src/commonTest/kotlin/dev/dimension/flare/ui/route/DeeplinkRouteTest.kt`, add tests:
```kotlin
@Test
fun temporaryTimelinePageRoundTripsDisplayModeAndSeparatesIdentity() {
    val listPage =
        DeeplinkRoute.Timeline.Page(
            accountType = AccountType.Specific(MicroBlogKey("me", "example.com")),
            pluginId = "dev.example.plugin",
            platformId = "ExamplePlugin",
            packageHash = "package-hash",
            pageId = "tag",
            title = UiText.Raw("Sci-Fi"),
            parameters = mapOf("tag" to "sci-fi"),
        )
    val gridPage = listPage.copy(display = TimelinePageDisplay.Grid)

    assertEquals(TimelinePageDisplay.List, listPage.display)
    assertEquals(listPage, DeeplinkRoute.parse(listPage.toUri()))
    assertEquals(gridPage, DeeplinkRoute.parse(gridPage.toUri()))
    assertNotEquals(listPage, gridPage)
    assertNotEquals(listPage.toString(), gridPage.toString())
}

@Test
fun temporaryTimelinePageDecodesLegacyEightFieldProtobufAsList() {
    // Encode using a local @Serializable 8-field RoutePackage mirror (fields 1..8 matching pre-display Page)
    // and assert DeeplinkRoute.parse(...) returns DeeplinkRoute.Timeline.Page with display == TimelinePageDisplay.List.
}
```
Note: Build the legacy 8-field payload inside the test using a private `@Serializable` 8-field `LegacyTimelinePage` + `ProtoBuf.encodeToHexString` (wrapped identically to `RoutePackage` / `DeeplinkRoute` polymorphism, or by stripping field 9 bytes / encoding with `ProtoBuf` via a local legacy test model or captured pre-change hex fixture before editing `DeeplinkRoute.kt`). Capture the real pre-change `route.toUri()` hex literal BEFORE modifying `DeeplinkRoute.kt` so the test locks exact binary wire compatibility!

In `shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/TimelinePageRefreshTest.kt`, add tests:
```kotlin
@Test
fun allowsGalleryModeAndAppearanceRespectPageDisplay() {
    val listPage = /* DeeplinkRoute.Timeline.Page with default display (List) */
    val gridPage = listPage.copy(display = TimelinePageDisplay.Grid)

    assertFalse(TimelinePagePresenter.allowsGalleryMode(listPage))
    assertTrue(TimelinePagePresenter.allowsGalleryMode(gridPage))

    // List page keeps user's Card/Plain/Gallery mode in TimelineAppearance (UI gates Gallery via allowsGalleryMode=false)
    // and always expands lineLimit to Int.MAX_VALUE.
    val globalGallery =
        TimelineAppearance(
            timelineDisplayMode = TimelineDisplayMode.Gallery,
            galleryContentDisplay = GalleryContentDisplay.Show,
            showMedia = false,
            expandContentWarning = true,
            lineLimit = 6,
        )
    val listResolved = TimelinePagePresenter.appearance(globalGallery, listPage)
    assertEquals(TimelineDisplayMode.Gallery, listResolved.timelineDisplayMode)
    assertEquals(Int.MAX_VALUE, listResolved.lineLimit)

    // Grid page forces Gallery mode while preserving other appearance preferences.
    val globalPlain =
        TimelineAppearance(
            timelineDisplayMode = TimelineDisplayMode.Plain,
            galleryContentDisplay = GalleryContentDisplay.Show,
            showMedia = false,
            expandContentWarning = true,
            lineLimit = 6,
        )
    val gridResolved = TimelinePagePresenter.appearance(globalPlain, gridPage)
    assertEquals(TimelineDisplayMode.Gallery, gridResolved.timelineDisplayMode)
    assertEquals(Int.MAX_VALUE, gridResolved.lineLimit)
    assertEquals(GalleryContentDisplay.Show, gridResolved.galleryContentDisplay)
    assertEquals(false, gridResolved.showMedia)
    assertEquals(true, gridResolved.expandContentWarning)
}
```
Also assert in `onlyPreviewsForTheCurrentReplyPageAreClearedFromItsAnchor` that a reply preview still clears when matching `page` (confirming `withoutRepliesOnPage` is unaffected).

- [ ] **Step 2: Capture pre-change 8-field ProtoBuf hex literal (before modifying `DeeplinkRoute.kt`) and run tests to verify failure**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.route.DeeplinkRouteTest" --tests "dev.dimension.flare.ui.presenter.TimelinePageRefreshTest"`
Expected: FAIL (unresolved `TimelinePageDisplay`, `display`, `allowsGalleryMode`, `appearance(base, page)`).

- [ ] **Step 3: Implement `TimelinePageDisplay`, `DeeplinkRoute.Timeline.Page.display`, and `TimelinePagePresenter` companion methods**

- In `shared/src/commonMain/kotlin/dev/dimension/flare/ui/route/DeeplinkRoute.kt`:
  - Add top-level `@Serializable public enum class TimelinePageDisplay { List, Grid }`
  - Append `val display: TimelinePageDisplay = TimelinePageDisplay.List` as the last constructor parameter of `DeeplinkRoute.Timeline.Page`.
- In `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/TimelinePagePresenter.kt`:
  - Replace `appearance(base: TimelineAppearance)` in `TimelinePagePresenter.Companion` with:
    - `public fun allowsGalleryMode(page: DeeplinkRoute.Timeline.Page): Boolean`
    - `public fun appearance(base: TimelineAppearance, page: DeeplinkRoute.Timeline.Page): TimelineAppearance`

- [ ] **Step 4: Run shared tests and WasmJS compile check**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.route.DeeplinkRouteTest" --tests "dev.dimension.flare.ui.presenter.TimelinePageRefreshTest" --tests "dev.dimension.flare.ui.presenter.TimelinePluginWidgetPresenterTest" :shared:compileKotlinWasmJs`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add shared/src/commonMain/kotlin/dev/dimension/flare/ui/route/DeeplinkRoute.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/TimelinePagePresenter.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/ui/route/DeeplinkRouteTest.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/ui/presenter/TimelinePageRefreshTest.kt
git commit -m "feat(shared): support display mode on TimelinePage route and presenter"
```

---

### Task 2: Plugin Wire Model & Mapper (`feature/plugin`)

**Files:**
- Modify: `feature/plugin/src/commonMain/kotlin/dev/dimension/flare/feature/plugin/wire/WireTimelineV1.kt:104-112`
- Modify: `feature/plugin/src/commonMain/kotlin/dev/dimension/flare/feature/plugin/adapter/PluginWireMapperV1.kt:397-410`
- Test: `feature/plugin/src/commonTest/kotlin/dev/dimension/flare/feature/plugin/adapter/PluginWireMapperV1Test.kt`
- Test: `feature/plugin/src/jvmTest/kotlin/dev/dimension/flare/feature/plugin/adapter/PluginDetailCapabilityTest.kt`

**Interfaces:**
- Consumes: `dev.dimension.flare.ui.route.TimelinePageDisplay`, `DeeplinkRoute.Timeline.Page(..., display = ...)` from Task 1
- Produces: `NavigationTargetV1.TimelinePage(val pageId: String, val title: WireTextV1, val parameters: Map<String, String> = emptyMap(), val display: TimelineDisplayV1 = TimelineDisplayV1.List)`

- [ ] **Step 1: Write failing unit and runtime integration tests**

In `feature/plugin/src/commonTest/kotlin/dev/dimension/flare/feature/plugin/adapter/PluginWireMapperV1Test.kt`, add a test `timelinePageTargetMapsDisplayModeAndRejectsInvalidWireValues`:
- Decode JSON via `PluginJsonV1.decodeFromString<NavigationTargetV1>(...)`:
  - Omitted `display` → `TimelineDisplayV1.List`
  - `"display":"List"` → `TimelineDisplayV1.List`
  - `"display":"Grid"` → `TimelineDisplayV1.Grid`
  - `"display":"gallery"` and `"display":null` → `assertFailsWith<SerializationException>`
- Map a `MangaV1` with two `MangaTagV1` entries targeting `NavigationTargetV1.TimelinePage`:
  - Tag 1 with `display = TimelineDisplayV1.Grid` → `DeeplinkRoute.Timeline.Page` with `display == TimelinePageDisplay.Grid`
  - Tag 2 with omitted `display` → `DeeplinkRoute.Timeline.Page` with `display == TimelinePageDisplay.List`
- Map the same `Grid` tag with a mapper whose capabilities omit `PluginAbiV1.Capabilities.TIMELINE_PAGE` → `ClickEvent.Noop`.

In `feature/plugin/src/jvmTest/kotlin/dev/dimension/flare/feature/plugin/adapter/PluginDetailCapabilityTest.kt`, add a test `mangaTagTimelinePagePreservesGridDisplayThroughPluginRuntime`:
- Install a minimal API v2 plugin declaring `flare.datasource.manga/v1` and `flare.datasource.timeline-page/v1` where `manga.detail` returns a `MangaV1` whose tag targets `{ type: "timelinePage", pageId: "tag-manga", title: { value: "Sci-Fi" }, parameters: { tag: "sci-fi" }, display: "Grid" }`.
- Load `mangaDetail(...)`, extract the tag's `ClickEvent.Deeplink`, parse `DeeplinkRoute.Timeline.Page`, and assert `route.display == TimelinePageDisplay.Grid`, `route.pageId == "tag-manga"`, `route.parameters == mapOf("tag" to "sci-fi")`.

- [ ] **Step 2: Run plugin tests to verify failure**

Run: `./gradlew :feature:plugin:jvmTest --tests "dev.dimension.flare.feature.plugin.adapter.PluginWireMapperV1Test" --tests "dev.dimension.flare.feature.plugin.adapter.PluginDetailCapabilityTest"`
Expected: FAIL (no `display` parameter on `NavigationTargetV1.TimelinePage`).

- [ ] **Step 3: Add `display` to `NavigationTargetV1.TimelinePage` and map it in `PluginWireMapperV1.target`**

- In `feature/plugin/src/commonMain/kotlin/dev/dimension/flare/feature/plugin/wire/WireTimelineV1.kt`:
  - Add `val display: TimelineDisplayV1 = TimelineDisplayV1.List` to `NavigationTargetV1.TimelinePage`.
- In `feature/plugin/src/commonMain/kotlin/dev/dimension/flare/feature/plugin/adapter/PluginWireMapperV1.kt`:
  - Map `TimelineDisplayV1.List -> TimelinePageDisplay.List` and `TimelineDisplayV1.Grid -> TimelinePageDisplay.Grid` when constructing `DeeplinkRoute.Timeline.Page`.

- [ ] **Step 4: Run plugin tests to verify pass**

Run: `./gradlew :feature:plugin:jvmTest --tests "dev.dimension.flare.feature.plugin.adapter.PluginWireMapperV1Test" --tests "dev.dimension.flare.feature.plugin.adapter.PluginDetailCapabilityTest"`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add feature/plugin/src/commonMain/kotlin/dev/dimension/flare/feature/plugin/wire/WireTimelineV1.kt \
  feature/plugin/src/commonMain/kotlin/dev/dimension/flare/feature/plugin/adapter/PluginWireMapperV1.kt \
  feature/plugin/src/commonTest/kotlin/dev/dimension/flare/feature/plugin/adapter/PluginWireMapperV1Test.kt \
  feature/plugin/src/jvmTest/kotlin/dev/dimension/flare/feature/plugin/adapter/PluginDetailCapabilityTest.kt
git commit -m "feat(plugin): support display mode on NavigationTargetV1.TimelinePage"
```

---

### Task 3: Android & Desktop `TimelinePageScreen` Wiring & UI Tests (`app`, `desktopApp`)

**Files:**
- Modify: `app/src/main/java/dev/dimension/flare/ui/screen/home/TimelinePageScreen.kt:30-71`
- Modify: `desktopApp/src/main/kotlin/dev/dimension/flare/ui/screen/home/TimelinePageScreen.kt:35-64`
- Create: `desktopApp/src/test/kotlin/dev/dimension/flare/ui/screen/home/TimelinePageScreenTest.kt`
- Create: `app/src/test/java/dev/dimension/flare/ui/screen/home/TimelinePageScreenTest.kt`

**Interfaces:**
- Consumes: `TimelinePageDisplay`, `DeeplinkRoute.Timeline.Page`, `TimelinePagePresenter.allowsGalleryMode(page)`, `TimelinePagePresenter.appearance(base, page)` from Task 1
- Produces:
  - `desktopApp`: internal `TimelinePageContent(page: DeeplinkRoute.Timeline.Page, state: TimelinePagePresenter.State, list: LazyStaggeredGridState)`
  - `app`: internal `AndroidTimelinePageLayoutConfig(val appearance: TimelineAppearance, val allowGalleryMode: Boolean)` and `resolveAndroidTimelinePageLayoutConfig(page: DeeplinkRoute.Timeline.Page, baseAppearance: TimelineAppearance): AndroidTimelinePageLayoutConfig`

- [ ] **Step 1: Write failing tests for Desktop and Android `TimelinePageScreen`**

Create `desktopApp/src/test/kotlin/dev/dimension/flare/ui/screen/home/TimelinePageScreenTest.kt` (using `createComposeRule()` and `FluentTheme`, similar to `GalleryGridLayoutTest`):
- Test `gridTimelinePageEnablesGalleryMultiColumnEvenUnderGlobalPlainMode`:
  - Provide `LocalTimelineAppearance` with `TimelineDisplayMode.Plain` and `LocalDensity` `Density(1f)` in a `600.dp x 600.dp` container.
  - Render `TimelinePageContent` with `page.display = TimelinePageDisplay.Grid` and 4 sample `UiTimelineV2.Post` items.
  - Assert `timeline-item:...` nodes occupy `> 1` distinct `boundsInRoot.left` columns (Gallery masonry active).
- Test `listTimelinePageStaysSingleColumnEvenUnderGlobalGalleryMode`:
  - Provide `LocalTimelineAppearance` with `TimelineDisplayMode.Gallery` and `LocalDensity` `Density(1f)` in a `600.dp x 600.dp` container.
  - Render `TimelinePageContent` with `page.display = TimelinePageDisplay.List` and 4 sample `UiTimelineV2.Post` items.
  - Assert all visible `timeline-item:...` nodes share `1` distinct `boundsInRoot.left` column (single-column list fallback, NOT gallery).

Create `app/src/test/java/dev/dimension/flare/ui/screen/home/TimelinePageScreenTest.kt`:
- Test `resolveAndroidTimelinePageLayoutConfigAppliesGridAndGuardsList`:
  - Call `resolveAndroidTimelinePageLayoutConfig(gridPage, plainAppearance)` and assert `allowGalleryMode == true`, `appearance.timelineDisplayMode == TimelineDisplayMode.Gallery`, `appearance.lineLimit == Int.MAX_VALUE`, and `appearance.galleryContentDisplay` is preserved.
  - Call `resolveAndroidTimelinePageLayoutConfig(listPage, galleryAppearance)` and assert `allowGalleryMode == false` and `appearance.lineLimit == Int.MAX_VALUE`.

- [ ] **Step 2: Run Android & Desktop tests to verify failure**

Run: `./gradlew :desktopApp:test --tests "dev.dimension.flare.ui.screen.home.TimelinePageScreenTest" :app:testDebugUnitTest --tests "dev.dimension.flare.ui.screen.home.TimelinePageScreenTest"`
Expected: FAIL (compile error: `resolveAndroidTimelinePageLayoutConfig` and `TimelinePageContent` not defined, 1-arg `TimelinePagePresenter.appearance` removed).

- [ ] **Step 3: Update Android and Desktop `TimelinePageScreen.kt`**

- In `app/src/main/java/dev/dimension/flare/ui/screen/home/TimelinePageScreen.kt`:
  - Add `internal data class AndroidTimelinePageLayoutConfig(val appearance: TimelineAppearance, val allowGalleryMode: Boolean)` and `internal fun resolveAndroidTimelinePageLayoutConfig(page: DeeplinkRoute.Timeline.Page, baseAppearance: TimelineAppearance): AndroidTimelinePageLayoutConfig` delegating to `TimelinePagePresenter.appearance(baseAppearance, page)` and `TimelinePagePresenter.allowsGalleryMode(page)`.
  - Use `resolveAndroidTimelinePageLayoutConfig(page, LocalTimelineAppearance.current)` in `TimelinePageScreen` to provide `LocalTimelineAppearance` and pass `allowGalleryMode = layoutConfig.allowGalleryMode` to `LazyStatusVerticalStaggeredGrid`.
- In `desktopApp/src/main/kotlin/dev/dimension/flare/ui/screen/home/TimelinePageScreen.kt`:
  - Extract internal `TimelinePageContent(page, state, list)` called by `TimelinePageScreen`.
  - Provide `LocalTimelineAppearance provides TimelinePagePresenter.appearance(LocalTimelineAppearance.current, page)`.
  - Pass `allowGalleryMode = TimelinePagePresenter.allowsGalleryMode(page)` to `LazyStatusVerticalStaggeredGrid`.

- [ ] **Step 4: Run Android & Desktop tests and compilation checks**

Run: `./gradlew :desktopApp:test --tests "dev.dimension.flare.ui.screen.home.TimelinePageScreenTest" :app:testDebugUnitTest --tests "dev.dimension.flare.ui.screen.home.TimelinePageScreenTest" :app:compileDebugKotlin :desktopApp:compileKotlin`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/dev/dimension/flare/ui/screen/home/TimelinePageScreen.kt \
  app/src/test/java/dev/dimension/flare/ui/screen/home/TimelinePageScreenTest.kt \
  desktopApp/src/main/kotlin/dev/dimension/flare/ui/screen/home/TimelinePageScreen.kt \
  desktopApp/src/test/kotlin/dev/dimension/flare/ui/screen/home/TimelinePageScreenTest.kt
git commit -m "feat(android,desktop): wire TimelinePage display mode into TimelinePageScreen"
```

---

### Task 4: iOS & macOS `TimelinePageScreen` Wiring & Apple Tests (`appleApp`)

**Files:**
- Modify: `appleApp/ios/UI/Screen/TimelineScreen.swift:114-137`
- Modify: `appleApp/macos/UI/Screen/TimelineScreen.swift:117-149`
- Create: `appleApp/iosControllerTests/TimelinePageDisplayTests.swift`
- Create: `appleApp/macosTests/MacTimelinePageDisplayTests.swift`

**Interfaces:**
- Consumes: `TimelinePageDisplay` (`.list`, `.grid`), `DeeplinkRoute.TimelinePage(..., display: ...)`, `TimelinePagePresenter.companion.allowsGalleryMode(page:)`, `TimelinePagePresenter.companion.appearance(base:page:)` from Task 1 (via `KotlinSharedUI` / `:apple-shared`)

- [ ] **Step 1: Write iOS and macOS tests**

Create `appleApp/iosControllerTests/TimelinePageDisplayTests.swift` (`@testable import Flare`):
- `testAllowsGalleryModeAndAppearanceMatchPageDisplay`:
  - Construct `DeeplinkRoute.TimelinePage` with `display: .list` and `display: .grid`.
  - Assert `TimelinePagePresenter.companion.allowsGalleryMode(page: listPage)` is `false` and `gridPage` is `true`.
  - Assert `TimelinePagePresenter.companion.appearance(base: plainAppearance, page: gridPage).timelineDisplayMode == .gallery` while preserving `galleryContentDisplay` and setting `lineLimit == Int32.max`.
  - Assert `TimelinePagePresenter.companion.appearance(base: galleryAppearance, page: listPage).lineLimit == Int32.max`.
- `testTimelinePageContentViewMountsGalleryForGridAndSingleColumnListForList`:
  - Render `TimelinePageContentView(page: ..., listState: ...)` inside a `UIHostingController` (sized `390 x 800`):
    - With `page.display == .grid` under global `.plain`: verify a `UIGalleryTimelineController` is mounted in the child view controller hierarchy.
    - With `page.display == .list` under global `.gallery`: verify `UIGalleryTimelineController` is NOT mounted (falls back to single-column `UITimelineCollectionViewController`).

Create `appleApp/macosTests/MacTimelinePageDisplayTests.swift`:
- `testTimelinePageDisplayBridgingAndRouteIdentity`:
  - Construct `DeeplinkRoute.TimelinePage` with `display: .list` and `display: .grid`.
  - Assert `TimelinePagePresenter.companion.allowsGalleryMode(page:)` returns `false` / `true`.
  - Assert `TimelinePagePresenter.companion.appearance(base:page:)` resolves `.gallery` for `.grid` (preserving `galleryContentDisplay` and `showMedia`) and preserves list fallback for `.list`.
  - Assert `Route.timelinePage(listPage) != Route.timelinePage(gridPage)`.

- [ ] **Step 2: Update `appleApp/ios/UI/Screen/TimelineScreen.swift` and `appleApp/macos/UI/Screen/TimelineScreen.swift`**

- In `appleApp/ios/UI/Screen/TimelineScreen.swift`:
  - Extract internal `TimelinePageContentView(page:listState:key:)` (used by `TimelinePageScreen`) passing `allowGalleryMode: TimelinePagePresenter.companion.allowsGalleryMode(page: page)` to `UITimelinePagingView(..., columnPolicy: .single)` and `.environment(\.timelineAppearance, TimelinePagePresenter.companion.appearance(base: timelineAppearance, page: page))`.
- In `appleApp/macos/UI/Screen/TimelineScreen.swift`:
  - Pass `allowGalleryMode: TimelinePagePresenter.companion.allowsGalleryMode(page: page)` to `TimelinePagingView` and update `.environment(\.timelineAppearance, TimelinePagePresenter.companion.appearance(base: timelineAppearance, page: page))`.

- [ ] **Step 3: Regenerate Xcode project and run Apple builds & tests**

Run:
```bash
xcodegen generate --spec appleApp/project.yml
xcodebuild test -project appleApp/Flare.xcodeproj -scheme MacTimelineTests -only-testing:MacTimelineTests/MacTimelinePageDisplayTests
xcodebuild build -project appleApp/Flare.xcodeproj -scheme macOS -destination 'platform=macOS'
```
And for iOS (pick an available installed iOS Simulator, e.g. from `xcrun simctl list devices available`):
```bash
xcodebuild test -project appleApp/Flare.xcodeproj -scheme TimelineControllerTests \
  -destination 'platform=iOS Simulator,name=<available simulator>' \
  -only-testing:TimelineControllerTests/TimelinePageDisplayTests
```
Expected: PASS (both test targets pass and full `macOS` app target compiles cleanly).

- [ ] **Step 4: Commit**

```bash
git add appleApp/ios/UI/Screen/TimelineScreen.swift \
  appleApp/macos/UI/Screen/TimelineScreen.swift \
  appleApp/iosControllerTests/TimelinePageDisplayTests.swift \
  appleApp/macosTests/MacTimelinePageDisplayTests.swift
git commit -m "feat(apple): wire TimelinePage display mode on iOS and macOS"
```

---

### Task 5: Plugin SDK Types, Docs & Verification (`feature/plugin/sdk`)

**Files:**
- Modify: `feature/plugin/sdk/skill/flare-plugin/flare-plugin.d.ts:569-574`
- Modify: `feature/plugin/sdk/skill/flare-plugin/ABI.md:521-531`
- Modify: `feature/plugin/sdk/skill/flare-plugin/references/wire-data.md:195-204`
- Modify: `feature/plugin/sdk/skill/flare-plugin/references/capabilities.md:155-182`
- Modify: `feature/plugin/sdk/skill/flare-plugin/references/recipes.md:385-415`
- Test: `feature/plugin/sdk/scripts/package.test.mjs`

**Interfaces:**
- Consumes: `NavigationTargetV1.TimelinePage.display?: "List" | "Grid"` wire contract from Task 2

- [ ] **Step 1: Add failing TypeScript type test in `feature/plugin/sdk/scripts/package.test.mjs`**

Add assertions alongside the existing `NavigationTargetV1` checks:
```ts
const gridTagPage: NavigationTargetV1 = {
  type: "timelinePage",
  pageId: "tag-manga",
  title: { value: "Sci-Fi" },
  parameters: { tag: "sci-fi" },
  display: "Grid",
};
const listPage: NavigationTargetV1 = {
  type: "timelinePage",
  pageId: "replies",
  title: { value: "Replies" },
  display: "List",
};
// @ts-expect-error TimelinePage display accepts only "List" or "Grid".
const invalidPageDisplay: NavigationTargetV1 = {
  type: "timelinePage",
  pageId: "bad",
  title: { value: "Bad" },
  display: "gallery",
};
void [gridTagPage, listPage, invalidPageDisplay];
```

- [ ] **Step 2: Run SDK test suite to verify failure**

Run: `cd feature/plugin/sdk && npm test`
Expected: FAIL (`display` does not exist in type `NavigationTargetV1`).

- [ ] **Step 3: Update `flare-plugin.d.ts` and SDK reference documentation**

- `feature/plugin/sdk/skill/flare-plugin/flare-plugin.d.ts`: add `display?: "List" | "Grid"` to the `timelinePage` variant of `NavigationTargetV1`.
- `feature/plugin/sdk/skill/flare-plugin/ABI.md`: document optional `display` (`"List"` default or `"Grid"`) and mention `MangaTagV1.target` alongside `PostV1.target` / `replyPreview.target`.
- `feature/plugin/sdk/skill/flare-plugin/references/wire-data.md`: update `timelinePage` shape to include `display?: "List" | "Grid"`.
- `feature/plugin/sdk/skill/flare-plugin/references/capabilities.md`: note that `"List"` (default) renders a single-column list and `"Grid"` renders a gallery waterfall (respecting `platform.showGalleryContent` / item `showGalleryContent`).
- `feature/plugin/sdk/skill/flare-plugin/references/recipes.md`: add a brief `MangaTagV1.target` snippet showing `{ type: "timelinePage", pageId: "tag", title: { value: "Sci-Fi" }, parameters: { tag: "sci-fi" }, display: "Grid" }`.

- [ ] **Step 4: Run SDK tests and full cross-module regression check**

Run:
```bash
(cd feature/plugin/sdk && npm test)
./gradlew :shared:jvmTest --tests "dev.dimension.flare.ui.route.DeeplinkRouteTest" --tests "dev.dimension.flare.ui.presenter.TimelinePageRefreshTest" \
  :feature:plugin:jvmTest --tests "dev.dimension.flare.feature.plugin.adapter.PluginWireMapperV1Test" --tests "dev.dimension.flare.feature.plugin.adapter.PluginDetailCapabilityTest" \
  :desktopApp:test --tests "dev.dimension.flare.ui.screen.home.TimelinePageScreenTest" \
  :app:testDebugUnitTest --tests "dev.dimension.flare.ui.screen.home.TimelinePageScreenTest" \
  :shared:compileKotlinWasmJs
```
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add feature/plugin/sdk/skill/flare-plugin/flare-plugin.d.ts \
  feature/plugin/sdk/skill/flare-plugin/ABI.md \
  feature/plugin/sdk/skill/flare-plugin/references/wire-data.md \
  feature/plugin/sdk/skill/flare-plugin/references/capabilities.md \
  feature/plugin/sdk/skill/flare-plugin/references/recipes.md \
  feature/plugin/sdk/scripts/package.test.mjs
git commit -m "docs(plugin-sdk): document display option on timelinePage navigation target"
```
