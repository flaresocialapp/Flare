# TimelinePage 插件自定义显示样式设计

日期：2026-12-26
状态：待确认（Draft）

---

## 1. 背景与意图（Intent & Why）

目前漫画详情页的 Tag（`MangaTagV1`）没有独立页面，点击后直接触发 `MangaTagV1.target`（`NavigationTargetV1`）。对于漫画类插件而言，Tag 点击后最自然的宿主内原生落地页是 `NavigationTargetV1.TimelinePage`（临时时间线页面），可以携带插件自定义的 `pageId` 和 `parameters`（如 `tagId`、`namespace`、`sort`）并通过 `capabilities.timelinePage.load` 分页拉取该 Tag 下的漫画列表。

但当前的 `TimelinePage` 从协议到四端 UI 均固定为单列列表：
- `NavigationTargetV1.TimelinePage` 和 `DeeplinkRoute.Timeline.Page` 没有显示样式字段；
- `TimelinePagePresenter.appearance(base)` 仅设置了 `lineLimit = Int.MAX_VALUE`，不覆写显示模式；
- Android / Desktop / iOS / macOS 的 `TimelinePageScreen` 均将 `allowGalleryMode` 保持为 `false` 且锁定单列，导致即使漫画列表适合画廊/瀑布流封面展示，也只能以单列帖子列表呈现。

本次设计允许**插件在 `NavigationTargetV1.TimelinePage` 上声明页面的显示样式**（`List` 或 `Grid`），使漫画 Tag（以及其他适合画廊展示的临时时间线页，如专题、合集、分类页）点进去后可以直接以原生画廊（Gallery）瀑布流呈现，同时完全保持现有评论/回复等列表型 `TimelinePage` 的默认行为不变。

---

## 2. 目标、非目标与反目标（Goals, Non-Goals, Anti-Goals）

### Goals
1. **插件 Wire 协议扩展（向后兼容）**：
   - `NavigationTargetV1.TimelinePage` 新增可选字段 `display: TimelineDisplayV1 = TimelineDisplayV1.List`，复用插件体系已有的 `TimelineDisplayV1`（`"List"` / `"Grid"`）枚举。
   - 省略 `display` 或显式传入 `"List"` 保持列表模式；传入 `"Grid"` 表示以画廊（Gallery）瀑布流模式展示。
2. **共享路由与 Presenter 统一解析**：
   - `shared` 新增顶层可序列化枚举 `TimelinePageDisplay`（`List` / `Grid`），并在 `DeeplinkRoute.Timeline.Page` 末尾追加带默认值的 `display: TimelinePageDisplay = TimelinePageDisplay.List`。
   - `PluginWireMapperV1.target(...)` 将 `NavigationTargetV1.TimelinePage.display` 映射为 `TimelinePageDisplay`。
   - `TimelinePagePresenter` 统一提供 `allowsGalleryMode(page)` 与 `appearance(base, page)`，集中决定是否启用画廊模式以及覆盖 `TimelineAppearance`。
3. **四端原生 `TimelinePageScreen` 一致接入**：
   - Android、Desktop、iOS、macOS 四端的 `TimelinePageScreen` 统一改用 `TimelinePagePresenter.appearance(base, page)` 和 `TimelinePagePresenter.allowsGalleryMode(page)`，复用各端现有的画廊瀑布流组件。
   - 封面下方的标题/正文显示继续沿用既有的 `GalleryContentDisplay`（用户全局设置 `Auto / Show / Hide`）+ 插件的 `platform.showGalleryContent` / `PostV1.showGalleryContent` / `FeedV1.showGalleryContent`。
4. **插件 SDK 契约与文档同步**：
   - 更新 `flare-plugin.d.ts`、`ABI.md`、`references/wire-data.md`、`references/capabilities.md`、`references/recipes.md` 及 `scripts/package.test.mjs` 类型检查测试。

### Non-Goals
- **不提供用户在 `TimelinePageScreen` 页面内切换/持久化显示样式的 UI**：页面显示形态由插件声明决定（用户仍可通过全局设置里的 `GalleryContentDisplay` 控制画廊卡片是否显示文案，或通过全局 `Plain` / `Card` 控制列表页风格）。
- **不暴露 `Card` / `Plain` 级别或列数/间距级别的插件控制**：与 `timelines` / `profileTabs` / `tabCatalog` 一致，插件只声明内容形态（`List` vs `Grid`），不覆盖用户全局列表外观偏好。
- **不在 `NavigationTargetV1.TimelinePage` 上新增页面级 `showGalleryContent` 覆写**：已有平台级 `platform.showGalleryContent` 与条目级 `PostV1.showGalleryContent` / `FeedV1.showGalleryContent`，足以覆盖漫画/视频画廊需要展示标题的场景。
- **不新增独立的漫画 Tag 专用页或 `NavigationTargetV1.Search` 路由**。
- **不在 Web 端新增 `TimelinePageScreen`**：Web 端当前尚未实现 `TimelinePageScreen` 与漫画详情页，本次仅确保 `shared` 的 WasmJS 编译不受影响。

### Anti-Goals
- **不得让评论/回复等列表型 `TimelinePage` 误进入画廊模式**：当 `page.display == TimelinePageDisplay.List`（包含未声明 `display` 的所有旧插件以及内置平台如 VVo 评论回复、Mastodon Featured Tags、Bluesky/Misskey 临时页）时，即使用户的全局 `TimelineAppearance.timelineDisplayMode` 设为 `Gallery`，`TimelinePageScreen` 也必须保持 `allowGalleryMode = false`（按既有行为回退为单列卡片/列表），绝不可误渲染为画廊瀑布流。
- **不得破坏 `CacheDatabase` 中已持久化的旧 `DeeplinkRoute.Timeline.Page` 缓存**：无需升级 `CACHE_DATABASE_VERSION` 或清空缓存，老的 ProtoBuf 编码 deeplink 必须无损反序列化为 `display = TimelinePageDisplay.List`。
- **不得破坏回复页去重逻辑（`withoutRepliesOnPage`）**：回复页的锚点去重继续按页面身份（`accountType`、`pluginId`、`platformId`、`packageHash`、`pageId`、`detailStatusKey`、`parameters`）匹配。

---

## 3. 约束（Constraints）

1. **ProtoBuf 向后兼容（`DeeplinkRoute.Timeline.Page`）**：
   - `DeeplinkRoute` 使用 `kotlinx.serialization.protobuf` 编解码为 `flare://<hex>`（并会被持久化在 `CacheDatabase` 的帖子 `clickEvent` / `replyPreview.target` 中）。
   - `display: TimelinePageDisplay = TimelinePageDisplay.List` **必须追加在 `DeeplinkRoute.Timeline.Page` 构造参数列表末尾**（紧跟 `detailStatusKey` 之后，作为第 9 个字段），且 `TimelinePageDisplay` 枚举顺序固定为 `List(0)`、`Grid(1)`，确保旧的 8 字段 ProtoBuf 字节流解码时自动落回 `TimelinePageDisplay.List`。
2. **插件 JSON Wire 兼容与 API 版本**：
   - `flare.datasource.timeline-page/v1` 本身已门控为 `apiVersion >= 2`（`PluginManifestValidatorV1.kt`）。
   - `NavigationTargetV1.TimelinePage` 新增 `val display: TimelineDisplayV1 = TimelineDisplayV1.List` 与 `TimelineManifestV1` / `ProfileTabManifestV1` / `TimelineDescriptorV1` 一致：在 `PluginJsonV1`（`encodeDefaults = true`, `explicitNulls = false`, `isLenient = false`）下，省略字段默认 `List`，合法值为 `"List"` / `"Grid"`，非法字符串由反序列化拒绝。
3. **Kotlin/Native → Swift 导出简洁性**：
   - `TimelinePageDisplay` 定义为 `dev.dimension.flare.ui.route` 包下的顶层 `@Serializable public enum class`（而非嵌套在 `DeeplinkRoute.Timeline.Page` 内部），确保 Apple 端 ObjC/Swift 导出名称清晰稳定（`TimelinePageDisplay.list` / `TimelinePageDisplay.grid`）。
   - `TimelinePagePresenter.companion` 提供 `allowsGalleryMode(page:)` 和 `appearance(base:page:)` 两个方法，避免 Swift 侧重复判断枚举或手工调用 `TimelineAppearance.doCopy(...)`。
   - 为避免破坏可能存在的单参调用，仅保留新的 `appearance(base: TimelineAppearance, page: DeeplinkRoute.Timeline.Page)` 并同步更新全部 4 个调用点（Android / Desktop / iOS / macOS 均已核实仅有这 4 处调用）。
4. **四端画廊渲染细节**：
   - **Android & Desktop**：`LazyStatusVerticalStaggeredGrid` 已有完整支持——当 `allowGalleryMode = true` 且 `LocalTimelineAppearance.current.timelineDisplayMode == TimelineDisplayMode.Gallery` 时，内部自动忽略 `columns = StaggeredGridCells.Fixed(1)` 并切换到 `TimelineGalleryGridCells`（响应式 2–5 列）与 `GalleryTimelineItem`（含加载占位与分页 footer）；当 `allowGalleryMode = false` 时，维持 `Fixed(1)` 单列，且若全局为 `Gallery` 自动降级为 `Card`。
   - **iOS**：`UITimelinePagingView` 已有完整支持——当 `allowGalleryMode == true && timelineDisplayMode == .gallery` 时自动切换到 `UIGalleryTimelinePagingView`（瀑布流画廊，支持 `.refreshable` 和导航栏安全区）；否则走 `UITimelineCollectionView` 并遵守 `columnPolicy: .single`。
   - **macOS**：`TimelinePagingView` 已有完整支持——当 `allowGalleryMode == true && timelineDisplayMode == .gallery` 时自动切换到 `MacGalleryTimelineMasonryView`（与普通画廊 `TimelineScreen(allowGalleryMode: true)` 行为一致）；否则走单列 `LazyVStack`。
   - **Presenter `key` / 身份隔离**：`Android` / `Desktop` 使用 `page.toString()` 作为 `producePresenter` key，`iOS` / `macOS` 的 `Route` 使用 `String(describing: self)` 参与 hash/equality，均会自动包含 `display` 字段；同一 `pageId` 以不同 `display` 打开时互不干扰。

---

## 4. 方案对比与选型（Approaches）

| 方案 | 做法 | 权衡 | 结论 |
| --- | --- | --- | --- |
| **方案 1（已选定）** | 在 `NavigationTargetV1.TimelinePage` 上复用 `TimelineDisplayV1`（`"List" \| "Grid"`），穿透到 `DeeplinkRoute.Timeline.Page`、`TimelinePagePresenter` 与四端 `TimelinePageScreen` | 改动聚焦、与 `timelines` / `profileTabs` / `tabCatalog` 协议完全统一，复用四端现成画廊组件，且同时惠及所有画廊类临时页；只提供 `List` / `Grid` 两档 | **采用** |
| **方案 2** | 在 `NavigationTargetV1.TimelinePage` 上暴露更细的样式对象（如 `card` / `plain` / `gallery`、页面级 `showGalleryContent` 等） | 与插件体系其他位置的 `List \| Grid` 抽象分裂；强行覆盖 `Card` / `Plain` 容易违背用户全局阅读偏好；协议和测试面更大 | 放弃 |
| **方案 3** | 不扩展 `TimelinePage`，改做漫画 Tag 专用页或新增 `NavigationTargetV1.Search` | 漫画站 Tag 依赖自定义参数，纯搜索词表达受限；四端重复维护新页面，其他临时画廊页无法复用 | 放弃 |

---

## 5. 详细设计

### 5.1 插件 Wire 与映射层（`feature/plugin`）

1. **`WireTimelineV1.kt`**（`feature/plugin/src/commonMain/kotlin/dev/dimension/flare/feature/plugin/wire/WireTimelineV1.kt`）
   ```kotlin
   @Serializable
   @SerialName("timelinePage")
   public data class TimelinePage(
       val pageId: String,
       val title: WireTextV1,
       val parameters: Map<String, String> = emptyMap(),
       val display: TimelineDisplayV1 = TimelineDisplayV1.List,
   ) : NavigationTargetV1
   ```
   - `WireTimelineValidationV1.kt` 现有对 `NavigationTargetV1.TimelinePage` 的校验保持不变（`display` 为非空枚举，由 JSON 反序列化校验合法性）。

2. **`PluginWireMapperV1.kt`**（`feature/plugin/src/commonMain/kotlin/dev/dimension/flare/feature/plugin/adapter/PluginWireMapperV1.kt`）
   - 在 `target(value: NavigationTargetV1)` 的 `is NavigationTargetV1.TimelinePage` 分支中，将 `value.display` 映射为 `TimelinePageDisplay`：
     ```kotlin
     display =
         when (value.display) {
             TimelineDisplayV1.List -> TimelinePageDisplay.List
             TimelineDisplayV1.Grid -> TimelinePageDisplay.Grid
         },
     ```

### 5.2 共享路由与 Presenter 层（`shared`）

1. **`DeeplinkRoute.kt`**（`shared/src/commonMain/kotlin/dev/dimension/flare/ui/route/DeeplinkRoute.kt`）
   - 新增顶层可序列化枚举：
     ```kotlin
     @Serializable
     public enum class TimelinePageDisplay {
         List,
         Grid,
     }
     ```
   - `DeeplinkRoute.Timeline.Page` 末尾追加字段：
     ```kotlin
     @Serializable
     public data class Page(
         val accountType: AccountType,
         val pluginId: String,
         val platformId: String,
         val packageHash: String,
         val pageId: String,
         val title: UiText,
         val parameters: Map<String, String> = emptyMap(),
         val detailStatusKey: MicroBlogKey? = null,
         val display: TimelinePageDisplay = TimelinePageDisplay.List,
     ) : Timeline()
     ```

2. **`TimelinePagePresenter.kt`**（`shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/TimelinePagePresenter.kt`）
   - 更新 `companion object`：
     ```kotlin
     public companion object {
         public fun allowsGalleryMode(page: DeeplinkRoute.Timeline.Page): Boolean =
             page.display == TimelinePageDisplay.Grid

         public fun appearance(
             base: TimelineAppearance,
             page: DeeplinkRoute.Timeline.Page,
         ): TimelineAppearance =
             when (page.display) {
                 TimelinePageDisplay.List -> base.copy(lineLimit = Int.MAX_VALUE)
                 TimelinePageDisplay.Grid ->
                     base.copy(
                         timelineDisplayMode = TimelineDisplayMode.Gallery,
                         lineLimit = Int.MAX_VALUE,
                     )
             }
     }
     ```
   - `withoutRepliesOnPage(page)` 保持原匹配规则不变。

### 5.3 四端 UI 层

| 平台 | 文件 | 改动 |
| --- | --- | --- |
| **Android** | `app/src/main/java/dev/dimension/flare/ui/screen/home/TimelinePageScreen.kt` | `LocalTimelineAppearance` 使用 `TimelinePagePresenter.appearance(LocalTimelineAppearance.current, page)`；`LazyStatusVerticalStaggeredGrid` 传入 `allowGalleryMode = TimelinePagePresenter.allowsGalleryMode(page)` |
| **Desktop** | `desktopApp/src/main/kotlin/dev/dimension/flare/ui/screen/home/TimelinePageScreen.kt` | `LocalTimelineAppearance` 使用 `TimelinePagePresenter.appearance(LocalTimelineAppearance.current, page)`；`LazyStatusVerticalStaggeredGrid` 传入 `allowGalleryMode = TimelinePagePresenter.allowsGalleryMode(page)` |
| **iOS** | `appleApp/ios/UI/Screen/TimelineScreen.swift` | `TimelinePageScreen` 中 `UITimelinePagingView` 传入 `allowGalleryMode: TimelinePagePresenter.companion.allowsGalleryMode(page: page)`；`.environment(\.timelineAppearance, ...)` 改用 `TimelinePagePresenter.companion.appearance(base: timelineAppearance, page: page)` |
| **macOS** | `appleApp/macos/UI/Screen/TimelineScreen.swift` | `TimelinePageScreen` 中 `TimelinePagingView` 传入 `allowGalleryMode: TimelinePagePresenter.companion.allowsGalleryMode(page: page)`；`.environment(\.timelineAppearance, ...)` 改用 `TimelinePagePresenter.companion.appearance(base: timelineAppearance, page: page)` |

### 5.4 插件 SDK 契约与文档（`feature/plugin/sdk`）

1. **`feature/plugin/sdk/skill/flare-plugin/flare-plugin.d.ts`**：
   - `NavigationTargetV1` 的 `timelinePage` 分支增加 `display?: "List" | "Grid"`（与 `TimelineDescriptorV1.display` 保持一致）：
     ```ts
     | { type: "timelinePage"; pageId: string; title: WireTextV1; parameters?: Record<string, string>; display?: "List" | "Grid" }
     ```
2. **SDK 文档同步**：
   - `feature/plugin/sdk/skill/flare-plugin/ABI.md`：在 API v2 temporary timeline pages 说明中补充可选 `display`（`"List"` 默认 / `"Grid"`），并提及 `MangaTagV1.target` 等同样可使用。
   - `feature/plugin/sdk/skill/flare-plugin/references/wire-data.md`：更新 `timelinePage` 目标签名为 `{ type: "timelinePage", pageId, title: WireTextV1, parameters?: Record<string, string>, display?: "List" | "Grid" }`。
   - `feature/plugin/sdk/skill/flare-plugin/references/capabilities.md`：更新 temporary timeline pages 章节，说明默认 `"List"` 为单列列表，`"Grid"` 启用画廊瀑布流布局（并配合 `showGalleryContent` 控制卡片文字展示）。
   - `feature/plugin/sdk/skill/flare-plugin/references/recipes.md`：在 Manga 章节补充示例，展示 `MangaTagV1.target` 使用 `{ type: "timelinePage", ..., display: "Grid" }` 打开画廊式 Tag 列表页。
3. **SDK 测试**：
   - `feature/plugin/sdk/scripts/package.test.mjs`：增加 `NavigationTargetV1` 带 `display: "Grid"` / `"List"` 合法以及非法值（如 `@ts-expect-error` `display: "gallery"`）的 TypeScript 类型断言。

---

## 6. 验证与测试范围（Verification）

1. **Plugin 模块（`feature/plugin`）**：
   - `PluginWireMapperV1Test`：验证 `NavigationTargetV1.TimelinePage` 省略 `display` / 显式 `List` / 显式 `Grid`（含 `MangaTagV1.target` 场景）正确映射到 `DeeplinkRoute.Timeline.Page.display`，并验证 `PluginJsonV1` 对合法值与非法值的反序列化行为。
   - `PluginDetailCapabilityTest`（或同类集成测试）：验证从 JS 插件返回带 `display: "Grid"` 的 `MangaTagV1.target` 端到端映射到 `TimelinePageDisplay.Grid`。
2. **Shared 模块（`shared`）**：
   - `DeeplinkRouteTest`：验证 `DeeplinkRoute.Timeline.Page` 在 `List` 与 `Grid` 下的 ProtoBuf 往返编解码，以及旧版 8 字段 ProtoBuf 编码向后兼容解码为 `TimelinePageDisplay.List`。
   - `TimelinePagePresenter` 单测：验证 `allowsGalleryMode` 与 `appearance(base, page)` 在 `List`（含 `base.timelineDisplayMode == Gallery` / `Plain` / `Card`）与 `Grid`（含保留 `galleryContentDisplay`、`showMedia` 等其他外观字段）下的所有组合行为。
3. **四端 UI 测试与编译验证**：
   - **Android & Desktop**：通过 Compose UI 测试（或 `TimelinePageScreen` 测试）验证 `display = Grid` 启用画廊渲染、`display = List` 在全局 `Gallery` 外观下不进入画廊模式；并跑通 Android / Desktop 编译与相关单测。
   - **iOS & macOS**：核实 Swift 侧编译与对应测试（可补充断言 `TimelinePagePresenter.companion.allowsGalleryMode` / `appearance` 与 `TimelinePageScreen` 视图分支的测试）。
   - **Plugin SDK**：运行 `feature/plugin/sdk/scripts/package.test.mjs` 确认类型定义与打包校验通过。

---

## 7. 留给实现者决定的细节（Left to the Builder）

- Android / Desktop / iOS / macOS 测试用例的具体组织位置与 fixture 构造方式（优先复用现有 `TimelinePage` / `MangaScreen` / `Gallery` 测试 helper）。
- 文档措辞的细节润色（需保持与 `feature/plugin/sdk/skill/flare-plugin/` 现有简洁英文风格一致）。
- 若 `TimelinePageScreen` 在 iOS 或 macOS 上需要抽一个薄内部内容视图以便于无 presenter 依赖的纯 UI 单测，由实现者按现有 SwiftUI 测试惯例决定。
