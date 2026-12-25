# Flare Android & iOS App Size Reduction Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Reduce both Android (Universal APK & Play AAB) and iOS (stripped `Flare.app` & App Store IPA) release sizes via medium-to-deep structural cleanup across dependencies, string resources, Koog agent tooling, social DTOs, Kotlin/Native ObjC exports, and Xcode Release settings without sacrificing features or visual quality.

**Architecture:** Six incremental, independently verifiable workstreams ordered from fastest-to-verify Android/KMP wins through shared DTO pruning to iOS export narrowing and Xcode/asset optimization. Each task ends with automated tests, lint checks, and a commit; the final task measures full Android & iOS Release sizes against the recorded baseline.

**Tech Stack:** Kotlin Multiplatform `2.4.21`, AGP `9.5.3`, Compose Multiplatform `1.13.0`, Koin Compiler Plugin `1.2.1`, Ktorfit `2.7.5`, Koog `1.3.0`, SKIE `0.10.17`, XcodeGen `2.45.4`, Xcode `27.3` (Swift `6.3`), Firebase iOS SDK `13.3.0`.

**Spec:** [docs/superpowers/specs/2026-12-25-app-size-reduction-design.md](../specs/2026-12-25-app-size-reduction-design.md)

## Global Constraints

- All Kotlin modules enforce `allWarningsAsErrors = true` and `ktlintCheck` (`:app:ktlintCheck :desktopApp:ktlintCheck`).
- Preserve `// START Non-FOSS component` / `// END Non-FOSS component` blocks in `app/build.gradle.kts` and `apple-shared/build.gradle.kts` so `.github/workflows/fdroid-nonfoss-check.yml` and F-Droid `sed` stripping keep passing.
- Keep `koin-plugin = "1.2.1"` pinned in `gradle/libs.versions.toml` (do not upgrade; `1.2.2–1.2.4` break Native framework linking on exported KLIBs).
- `appleApp/project.yml` is the sole source of truth for `appleApp/Flare.xcodeproj`; regenerate via `xcodegen generate --spec appleApp/project.yml` after any Apple project edit.
- Preserve JVM (`:desktopApp`), macOS (`appleApp` `macOS` scheme), and wasmJs compilation and test suites across all shared module edits.
- Never exclude `META-INF/services/**` in Android packaging rules.
- Do not remove `sqlite-bundled`, iOS `AppIcon.icon`, Nostr `quartz`/`secp256k1`, or Android `x86`/`x86_64` ABIs.
- When running `:apple-shared:linkReleaseFrameworkIosArm64` or `xcodebuild` Release iOS builds locally, pass `GRADLE_JVM_ARGS="-Xmx8G -Dfile.encoding=UTF-8"` (4 GB default heap OOMs during Native release linking).

## Review Focus

- **Legacy Android locale qualifiers under `localeFilters`**: `iw-rIL`, `no-rNO`, `sr-rSP`, `zh-rCN`, and `zh-rTW` can be silently dropped if BCP-47 tags do not match AGP 9 expectations → pinned by Task 1 `apkanalyzer resources configs` check asserting all 30 Flare locales survive.
- **`compose-ui` formatted strings (`%1$s`, `%d`, quotes/apostrophes) across Android AAPT2 and Desktop Compose resources**: format-argument mismatches or invalid Android XML escapes break compilation or crash at runtime → pinned by Task 2 unit tests covering plain + multi-arg formatted strings on both Android and JVM plus full AAPT2 release compile.
- **`FlareSimpleTool` non-reflective `ToolDescriptor` parity for nested objects, lists, enums, nullable fields, optional defaults, and `@LLMDescription`**: silent schema drift would break OpenAI tool calls at runtime → pinned by Task 3 before/after snapshot test asserting identical `ToolDescriptor` across all 48 tools.
- **DTO value-equality & JSON deserialization regressions after Misskey/XQT pruning and `data class` → `class` conversion**: converting a DTO compared by value in tests/caches or removing a still-read property breaks behavior silently → pinned by Task 4 & Task 5 full module test suites + release R8 verification.
- **iOS/macOS Koin DI resolution for non-exported `social/*` modules, Firebase Analytics/Crashlytics bootstrap, and Swift reflection safety**: dropping `export(...)`, switching to `FirebaseAnalyticsCore`, or tightening `-ObjC`/reflection metadata could break runtime DI, crash reporting, or SwiftUI/Codable behavior → pinned by Task 6 Koin resolution test + Task 7 `iOSTests`, `TimelineControllerTests`, and `MacTimelineTests`.

---

## File Structure Map

| Task | Created / Modified Files | Responsibility |
| --- | --- | --- |
| Task 1 | `gradle/libs.versions.toml`, `app/build.gradle.kts`, `build-logic/src/main/kotlin/dev/dimension/flare/buildlogic/FlareConventionSupport.kt` | Drop dead Android deps (`jna`, `media3-ui`, release `ui-tooling`), clean packaging excludes, restrict `localeFilters` to Flare's 30+1 locales |
| Task 2 | `compose-ui/src/strings/**` (moved from `compose-ui/src/commonMain/composeResources`), `compose-ui/build.gradle.kts`, `compose-ui/src/commonMain/kotlin/dev/dimension/flare/ui/strings/ComposeUiString.kt`, `compose-ui/src/androidMain/...`, `compose-ui/src/jvmMain/...`, `compose-ui/src/commonMain/kotlin/**` (call sites), `desktopApp/build.gradle.kts`, `compose-ui/src/jvmTest/.../ComposeUiStringTest.kt` | Reconcile 107 overlapping strings from `:app`, route Android to native `R.string` and Desktop to Compose Multiplatform `Res.string` from one XML root |
| Task 3 | `gradle/libs.versions.toml`, `feature/agent/build.gradle.kts`, `feature/agent/src/commonMain/kotlin/dev/dimension/flare/feature/agent/common/FlareSimpleTool.kt`, `feature/agent/src/commonMain/kotlin/dev/dimension/flare/feature/agent/common/SerialToolDescriptor.kt`, 11 tool files in `feature/agent/src/commonMain/**`, `feature/agent/src/commonTest/.../ToolDescriptorParityTest.kt` | Replace `koog-agents` umbrella with exact submodules, replace reflective `SimpleTool` with `SerialDescriptor`-based `FlareSimpleTool`, exclude `ktor-server`/`jansi`/`jackson`/`kotlin-reflect`/`kotlinx-schema` where link-safe |
| Task 4 | `social/misskey/src/commonMain/kotlin/dev/dimension/flare/data/network/misskey/api/**`, `social/misskey/src/commonMain/kotlin/dev/dimension/flare/data/network/misskey/MisskeyService.kt`, `social/misskey/src/commonMain/kotlin/dev/dimension/flare/data/network/misskey/api/model/**` | Delete 17 unused Misskey API interfaces, prune unused methods from the 12 used APIs, delete unreachable models, trim dead fields/enums (e.g., `IUpdateRequest.Lang`), convert pure wire response DTOs to `class` |
| Task 5 | `social/xqt/src/commonMain/kotlin/dev/dimension/flare/data/network/xqt/XQTService.kt`, `social/xqt/src/commonMain/kotlin/dev/dimension/flare/data/network/xqt/api/**`, `social/xqt/src/commonMain/kotlin/dev/dimension/flare/data/network/xqt/model/**`, `social/bluesky/api/lexicon-roots.txt`, `app/src/main/keepRules/app.keep` | Delete 4 unused XQT APIs and unused methods, remove unreachable models and unused response fields, convert pure wire DTOs to `class`, audit Bluesky roots and Ktorfit keep rule |
| Task 6 | `apple-shared/build.gradle.kts`, `shared/src/**`, `feature/plugin/src/**`, `feature/agent/src/**`, `feature/subscription/src/**`, `feature/login*/src/**`, `social/*/src/**`, `appleApp/iosControllerTests/AppleKoinResolutionTests.swift` | Stop exporting 0-ref modules (`fanbox`, `pixiv`, `vvo`), annotate non-Swift-facing public APIs with `@HiddenFromObjC`, tune SKIE package features, verify Koin DI boots cleanly |
| Task 7 | `appleApp/project.yml`, `appleApp/ios/Assets.xcassets/app_icon_preview_*.imageset/*.png`, `appleApp/ios/Assets.xcassets/AppIcon_*.appiconset/*.png` | Enable Release `-Osize`, `GCC_OPTIMIZATION_LEVEL = s`, `ASSETCATALOG_COMPILER_OPTIMIZATION = space`, deduplicate `-ObjC`, test `LLVM_LTO` & `SWIFT_REFLECTION_METADATA_LEVEL`, switch `FirebaseAnalytics` → `FirebaseAnalyticsCore`, convert wide-gamut preview & alternate icon PNGs to sRGB 8-bit |
| Task 8 | `docs/superpowers/specs/2026-12-25-app-size-reduction-design.md` (append final measured results table) | Run full Android/Desktop/F-Droid/iOS/macOS regression gates and record final verified before/after size report |

---

### Task 1: Android Dead Dependencies, Packaging Exclusions & Locale Filtering

**Files:**
- Modify: `gradle/libs.versions.toml:251-258`
- Modify: `app/build.gradle.kts:165-175`
- Modify: `build-logic/src/main/kotlin/dev/dimension/flare/buildlogic/FlareConventionSupport.kt:90-120`

**Interfaces:**
- Consumes: `app/src/main/res/values-*` directory list (30 translated locales + default `values`).
- Produces: Slimmed `libs.bundles.compose` (without `ui-tooling`), slimmed `libs.bundles.media3` (without `media3-ui`), clean `FlareAndroidApplicationSpec` packaging & `localeFilters` configuration.

- [ ] **Step 1: Verify zero references to removed dependencies before editing**

Run:
```bash
grep -rn "PlayerView\|media3\.ui\." app/src/ compose-ui/src/ | grep -v "media3\.ui\.compose"
grep -rn "com\.sun\.jna" app/src/ shared/src/ social/ feature/
```
Expected: zero matches for `media3.ui` views; only `shared/src/jvmMain` (desktop) references `jna` (not Android `:app`).

- [ ] **Step 2: Remove dead dependencies in `gradle/libs.versions.toml` and `app/build.gradle.kts`**

1. In `gradle/libs.versions.toml`:
   - Remove `"ui-tooling"` from `bundles.compose` (keep `debugImplementation(libs.ui.tooling)` in `app/build.gradle.kts`).
   - Remove `"media3-ui"` from `bundles.media3` (keep `media3-ui-compose`).
2. In `app/build.gradle.kts`:
   - Delete `implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")`.
   - Leave surrounding `// START Non-FOSS component` / `// END Non-FOSS component` blocks untouched.

- [ ] **Step 3: Consolidate packaging excludes and add `localeFilters` in `FlareConventionSupport.kt`**

In `build-logic/src/main/kotlin/dev/dimension/flare/buildlogic/FlareConventionSupport.kt` (`FlareAndroidApplicationSpec.apply`):
1. Consolidate the two `packaging { resources { excludes ... } }` blocks into one and exclude:
   - `"/META-INF/{AL2.0,LGPL2.1}"`
   - `"DebugProbesKt.bin"`
   - `"org/fusesource/jansi/**"`
   - `"META-INF/native-image/**"`
   - `"META-INF/androidx/**/LICENSE.txt"`
   - `"META-INF/*LICENSE*"`
   - `"META-INF/DEPENDENCIES"`
   - `"META-INF/*.version"`
   (Explicitly do **not** exclude `META-INF/services/**`.)
2. Under `androidResources { ... }`, derive `localeFilters` from `project.file("src/main/res")` `values-*` directories (mapping `values-xx-rYY` → `"b+xx+YY"` or `"xx-YY"`, preserving `en`, `iw-rIL` → `"iw-IL"` + `"he-IL"`, `no-rNO` → `"no-NO"` + `"nb"`, `sr-rSP` → `"sr-SP"` + `"sr"`, `zh-rCN` → `"zh-CN"`, `zh-rTW` → `"zh-TW"` — verify exact AGP 9 `localeFilters` syntax and resulting `resources.arsc` configs in Step 4).

- [ ] **Step 4: Build Android Release and verify APK contents, locales, and tests**

Run:
```bash
./gradlew :app:assembleRelease :app:bundleRelease :app:ktlintCheck :app:testDebugUnitTest --stacktrace
```
Then verify via `apkanalyzer` and Python:
```bash
APKANALYZER="$HOME/Library/Android/sdk/cmdline-tools/latest/bin/apkanalyzer"
APK="app/build/outputs/apk/release/app-release.apk"
"$APKANALYZER" apk file-size "$APK"
"$APKANALYZER" apk download-size "$APK"
"$APKANALYZER" resources configs --type string "$APK"
unzip -l "$APK" | grep -E "jnidispatch|jansi|PreviewActivity" || echo "Clean: no JNA/jansi"
```
Expected:
- Build & tests PASS with 0 warnings.
- `libjnidispatch.so` and `jansi` files are absent from APK (0 hits), `lib/mips`, `lib/mips64`, `lib/armeabi` are gone.
- `resources configs --type string` drops from 112 locales down to ~31–35 locales, and **every one** of Flare's 30 translated locales (`af-rZA`, `ar-rSA`, `bg-rBG`, `ca-rES`, `cs-rCZ`, `da-rDK`, `de-rDE`, `el-rGR`, `en-rUS`, `fi-rFI`, `fr-rFR`, `hu-rHU`, `it-rIT`, `iw-rIL`, `ja-rJP`, `ko-rKR`, `nl-rNL`, `no-rNO`, `pl-rPL`, `pt-rBR`, `pt-rPT`, `ro-rRO`, `ru-rRU`, `sr-rSP`, `sv-rSE`, `tr-rTR`, `uk-rUA`, `vi-rVN`, `zh-rCN`, `zh-rTW`) plus `default` is present! (If any Flare locale is missing due to BCP-47 mapping, adjust the tag mapping in Step 3 and re-verify.)
- APK drops by ~1.8–2.5 MB.

- [ ] **Step 5: Commit**

```bash
git add gradle/libs.versions.toml app/build.gradle.kts build-logic/src/main/kotlin/dev/dimension/flare/buildlogic/FlareConventionSupport.kt
git commit -m "chore(android): remove unused deps, exclude desktop metadata, and filter locales"
```

---

### Task 2: Reconcile `compose-ui` Overlapping Strings & Native Android String Resolution

**Files:**
- Modify: `compose-ui/src/commonMain/composeResources/values-*/strings.xml` (29 non-English locales — reconcile 107 overlapping keys from `app/src/main/res/values-*/strings.xml`, then move directory to `compose-ui/src/strings/`)
- Modify: `compose-ui/build.gradle.kts`
- Modify: `desktopApp/build.gradle.kts:165-175`
- Create: `compose-ui/src/commonMain/kotlin/dev/dimension/flare/ui/strings/ComposeUiString.kt`
- Create: `compose-ui/src/androidMain/kotlin/dev/dimension/flare/ui/strings/ComposeUiString.android.kt`
- Create: `compose-ui/src/jvmMain/kotlin/dev/dimension/flare/ui/strings/ComposeUiString.jvm.kt`
- Modify: `compose-ui/src/commonMain/kotlin/**` (call sites using `Res.string.*` / `StringResource`)
- Modify: `compose-ui/src/jvmTest/kotlin/**` (tests using `Res.string.*`)
- Create: `compose-ui/src/jvmTest/kotlin/dev/dimension/flare/ui/strings/ComposeUiStringTest.kt`

**Interfaces:**
- Consumes: Single XML string root at `compose-ui/src/strings/values*/strings.xml`.
- Produces:
  - Generated `internal enum class ComposeUiString` (or `internal object ComposeUiStrings` constants) with one entry per `<string name="...">` in `compose-ui/src/strings/values/strings.xml`.
  - `@Composable internal expect fun composeString(key: ComposeUiString): String`
  - `@Composable internal expect fun composeString(key: ComposeUiString, vararg formatArgs: Any): String`
  - Android `actual` backed directly by `dev.dimension.flare.compose.ui.R.string.*` via `androidx.compose.ui.res.stringResource`; JVM `actual` backed by Compose Multiplatform `Res.string.*` via `org.jetbrains.compose.resources.stringResource`.

- [ ] **Step 1: Reconcile the 107 overlapping string keys across all 29 non-English locales (`:app` authoritative)**

Write and run a one-shot Python script to sync every key present in both `app/src/main/res/values-<locale>/strings.xml` and `compose-ui/src/commonMain/composeResources/values-<locale>/strings.xml` so `compose-ui` adopts `:app`'s exact `<string>` element text/attributes for those 107 keys across all 29 non-English locales, leaving non-overlapping keys untouched.
Verify with a quick Python diff check:
- Overlap mismatch count across all 30 locales drops to **0** (including `tr-rTR` `home_tab_for_you_title`, `ja-rJP`, and `sr-rSP`).
- Non-overlapping key counts in every `compose-ui` locale file remain unchanged.

- [ ] **Step 2: Move `compose-ui/src/commonMain/composeResources` → `compose-ui/src/strings` and wire Gradle sources + codegen**

1. Move `compose-ui/src/commonMain/composeResources` to `compose-ui/src/strings` via `git mv`.
2. Update `desktopApp/build.gradle.kts:168` from `compose-ui/src/commonMain/composeResources` to `compose-ui/src/strings`.
3. In `compose-ui/build.gradle.kts`:
   - Move `implementation(compose("org.jetbrains.compose.components:components-resources"))` from `commonMain` to `jvmMain`.
   - Configure `compose.resources { customDirectory(sourceSetName = "jvmMain", directoryProvider = provider { layout.projectDirectory.dir("src/strings") }); packageOfResClass = "dev.dimension.flare.compose.ui"; generateResClass = always }` so **only `jvmMain`** runs Compose Multiplatform resource generation (verify Android does **not** run `copyAndroidMainComposeResourcesToAndroidAssets` or generate `String0..6.commonMain.kt`!).
   - Configure `kotlin.android { ... }` (via AGP KMP Android library sourceSets `androidMain.res.srcDirs("src/strings")` — verify exact AGP 9.5.3 `KotlinMultiplatformAndroidLibraryTarget` DSL for adding Android `res` dir) so AAPT2 compiles `compose-ui/src/strings/values*/strings.xml` into `dev.dimension.flare.compose.ui.R.string.*`.
   - Register a Gradle task `generateComposeUiStrings` (inputs: `src/strings/values/strings.xml`, outputs: generated `commonMain`, `androidMain`, `jvmMain` Kotlin files) that generates:
     - `ComposeUiString` enum containing all 605 string keys (with `internal` visibility).
     - `androidMain` mapping function `internal fun ComposeUiString.toAndroidResId(): Int` returning `R.string.<key>` via a `when (this)` switch (or `IntArray` indexed by `ordinal` — `IntArray` is even smaller in DEX!).
     - `jvmMain` mapping function `internal fun ComposeUiString.toComposeResource(): StringResource` returning `Res.string.<key>`.
   - Wire generated dirs into `commonMain`, `androidMain`, and `jvmMain` Kotlin source sets, and ensure `runKtlint*` / `compileKotlin*` tasks depend on `generateComposeUiStrings`.

- [ ] **Step 3: Write failing test `ComposeUiStringTest.kt` covering Review Focus (plain & formatted strings)**

Create `compose-ui/src/jvmTest/kotlin/dev/dimension/flare/ui/strings/ComposeUiStringTest.kt`:
- Assert every `ComposeUiString.entries` key resolves cleanly via `toComposeResource()` (non-empty string in default locale).
- Assert a plain string (e.g., `ComposeUiString.more`) and a format-argument string (pick a real `%1$s`/`%d` key from `compose-ui/src/strings/values/strings.xml`) render expected formatted output through `composeString(...)`.
- Run `./gradlew :compose-ui:jvmTest --tests "*ComposeUiStringTest*"` and verify it FAILS (unresolved `composeString` before Step 4).
- Also add an Android verification check (in `compose-ui/src/androidDeviceTest` or via AAPT2 release compile + `:app:testDebugUnitTest`) confirming all 32 `values*/strings.xml` compile cleanly under AAPT2 with zero XML escape errors.

- [ ] **Step 4: Implement `ComposeUiString.kt` expect/actual wrappers and migrate `compose-ui` call sites**

1. Create `compose-ui/src/commonMain/kotlin/dev/dimension/flare/ui/strings/ComposeUiString.kt` declaring:
   - `@Composable internal expect fun composeString(key: ComposeUiString): String`
   - `@Composable internal expect fun composeString(key: ComposeUiString, vararg formatArgs: Any): String`
2. Implement `androidMain` actual using `androidx.compose.ui.res.stringResource(key.toAndroidResId())` and `stringResource(key.toAndroidResId(), *formatArgs)`.
3. Implement `jvmMain` actual using `org.jetbrains.compose.resources.stringResource(key.toComposeResource())` and `stringResource(key.toComposeResource(), *formatArgs)`.
4. Replace `StringResource` references in `ComposeReplyRestrictionMenu.kt`, `UiTimelineComponent.kt`, and `TabIcon.kt` with `ComposeUiString`, and update all `stringResource(Res.string.<k>...)` call sites across `compose-ui/src/commonMain` and `compose-ui/src/jvmTest` to `composeString(ComposeUiString.<k>...)`.
5. Fix any Android XML escape issues AAPT2 flags across the 32 locale XML files (e.g., unescaped `'`, `%`, or `formatted="false"` if needed).

- [ ] **Step 5: Run tests, lint, and verify Android APK drops `String*.commonMainKt` and `assets/composeResources`**

Run:
```bash
./gradlew :compose-ui:jvmTest :desktopApp:test :app:assembleRelease :app:ktlintCheck :desktopApp:ktlintCheck --stacktrace
```
Verify APK:
```bash
APK="app/build/outputs/apk/release/app-release.apk"
unzip -l "$APK" | grep "composeResources" || echo "Clean: 0 composeResources assets"
"$HOME/Library/Android/sdk/cmdline-tools/latest/bin/apkanalyzer" dex packages --proguard-mappings app/build/outputs/mapping/release/mapping.txt "$APK" | grep "compose\.ui\.String" || echo "Clean: 0 String*_commonMainKt classes"
"$HOME/Library/Android/sdk/cmdline-tools/latest/bin/apkanalyzer" apk file-size "$APK"
```
Expected:
- All tests & ktlint PASS.
- **0** `assets/composeResources` files and **0** `compose.ui.String*` DEX classes in `app-release.apk`.
- APK raw DEX drops by ~1.1 MB and compressed APK drops by ~0.7–0.9 MB.

- [ ] **Step 6: Commit**

```bash
git add compose-ui desktopApp/build.gradle.kts
git commit -m "refactor(compose-ui): use native Android R.string and reconcile shared translations"
```

---

### Task 3: `feature:agent` Koog Submodule Split & Non-Reflective `FlareSimpleTool`

**Files:**
- Modify: `gradle/libs.versions.toml` (add granular `koog-*` submodule library aliases; remove unused `koog-agents` umbrella alias)
- Modify: `feature/agent/build.gradle.kts`
- Create: `feature/agent/src/commonMain/kotlin/dev/dimension/flare/feature/agent/common/SerialToolDescriptor.kt`
- Create: `feature/agent/src/commonMain/kotlin/dev/dimension/flare/feature/agent/common/FlareSimpleTool.kt`
- Modify: all 11 tool files containing the 48 `SimpleTool<Args>` subclasses in `feature/agent/src/commonMain/**`
- Create: `feature/agent/src/commonTest/kotlin/dev/dimension/flare/feature/agent/common/ToolDescriptorParityTest.kt`
- Modify: `build-logic/src/main/kotlin/dev/dimension/flare/buildlogic/FlareConventionSupport.kt` (exclude `kotlin/**/*.kotlin_builtins` once `kotlin-reflect` is verified absent from Android)

**Interfaces:**
- Consumes: `ai.koog.agents.core.tools.Tool<TArgs, String>`, `ToolDescriptor`, `ToolParameterDescriptor`, `ToolParameterType`, `@LLMDescription` (which carries `@kotlinx.serialization.SerialInfo`), `kotlinx.serialization.descriptors.SerialDescriptor`.
- Produces:
  - `internal fun buildToolDescriptor(name: String, description: String, argsDescriptor: SerialDescriptor): ToolDescriptor`
  - `internal abstract class FlareSimpleTool<TArgs>(argsSerializer: KSerializer<TArgs>, argsType: TypeToken, name: String, description: String) : Tool<TArgs, String>` (exact drop-in replacement for `SimpleTool<TArgs>` with direct `ToolDescriptor` and `argsSerializer`-backed decode/encode, zero `kotlin-reflect` / `kotlinx-schema-generator`).

- [ ] **Step 1: Capture baseline `ToolDescriptor` parity test BEFORE migrating tools**

Create `feature/agent/src/commonTest/kotlin/dev/dimension/flare/feature/agent/common/ToolDescriptorParityTest.kt`:
- Write a test exercising `buildToolDescriptor` against representative `@Serializable` arg classes covering every shape used by Flare's 48 tools:
  - required vs optional (defaulted) parameters
  - nullable vs non-nullable fields
  - primitives (`String`, `Int`, `Long`, `Double`, `Boolean`)
  - `List<T>` (primitive & object elements)
  - `enum class` parameters (with `@SerialName` if used)
  - nested `@Serializable` object parameters
  - `@LLMDescription` on parameters and nested fields
- Also write a test that compares `buildToolDescriptor(tool.name, tool.description, serializer<Args>().descriptor)` directly against the existing Koog `SimpleTool.descriptor` for a representative set of real Flare tools (or ALL 48 tools via a helper instantiating each Args descriptor!) so any discrepancy fails the test immediately.

- [ ] **Step 2: Run the parity test to verify baseline failure (before `SerialToolDescriptor` exists)**

Run: `./gradlew :feature:agent:jvmTest --tests "*ToolDescriptorParityTest*"`
Expected: FAIL (unresolved `buildToolDescriptor`).

- [ ] **Step 3: Implement `SerialToolDescriptor.kt` and `FlareSimpleTool.kt`**

1. In `feature/agent/src/commonMain/kotlin/dev/dimension/flare/feature/agent/common/SerialToolDescriptor.kt`:
   - Implement `internal fun buildToolDescriptor(name: String, description: String, argsDescriptor: SerialDescriptor): ToolDescriptor`.
   - Walk `0 until argsDescriptor.elementsCount`:
     - Extract element name (`getElementName(i)`), `@LLMDescription` from `getElementAnnotations(i)` (filtering `LLMDescription::class` — populated at compile time by `@SerialInfo`), `isOptional = argsDescriptor.isElementOptional(i)`, and recursively map `getElementDescriptor(i)` to `ToolParameterType` (`String`, `Integer`, `Float`, `Boolean`, `Enum`, `List`, `Object`, `AnyOf`/`Null` matching Koog's `ToolParameterType` hierarchy — inspect `ToolParameterType` subclasses via `javap` to match Koog 1.3.0's exact output!).
     - Partition into `requiredParameters` (`!isOptional`) and `optionalParameters` (`isOptional`).
2. In `feature/agent/src/commonMain/kotlin/dev/dimension/flare/feature/agent/common/FlareSimpleTool.kt`:
   - Implement `internal abstract class FlareSimpleTool<TArgs>(private val argsSerializer: KSerializer<TArgs>, argsType: TypeToken, name: String, description: String) : Tool<TArgs, String>(argsType = argsType, resultType = typeToken<String>(), descriptor = buildToolDescriptor(name, description, argsSerializer.descriptor))`.
   - Implement `override fun encodeResultToString(result: String, serializer: JSONSerializer): String = result` (matching `SimpleTool`).
   - Provide an inline factory or constructor convenience if useful (`argsSerializer = serializer<TArgs>()`).

- [ ] **Step 4: Run `ToolDescriptorParityTest` to prove 100% parity with Koog's reflective `SimpleTool` BEFORE swapping dependencies**

Run: `./gradlew :feature:agent:jvmTest --tests "*ToolDescriptorParityTest*"`
Expected: PASS — every single tested tool produces an identical `ToolDescriptor` to Koog's `SimpleTool`.

- [ ] **Step 5: Migrate all 48 `SimpleTool` subclasses in `feature/agent/src/commonMain` to `FlareSimpleTool`**

Update all 11 tool files (`StatusInsightTools.kt`, `LoadNotificationsTool.kt`, `ComposePostTool.kt`, `AgentPostActionTools.kt`, `AgentSubscriptionTools.kt`, `PluginAuthoringTools.kt`, `AgentBuiltInTimelineTools.kt`, `AgentLocalCacheTools.kt`, `AgentListTools.kt`, `AgentRelationTools.kt`, `AgentTools.kt`) to extend `FlareSimpleTool<Args>(argsSerializer = Args.serializer(), argsType = typeToken<Args>(), ...)` instead of `SimpleTool<Args>(...)`. Remove unused `SimpleTool` imports.

- [ ] **Step 6: Replace `koog-agents` umbrella with minimal submodules and exclude unused transitives**

1. In `gradle/libs.versions.toml` and `feature/agent/build.gradle.kts`:
   - Replace `libs.koog.agents` with explicit submodules:
     - `moe.tlaster.koog:agents-core`
     - `moe.tlaster.koog:agents-features-event-handler`
     - `moe.tlaster.koog:agents-features-memory` (already present)
     - `moe.tlaster.koog:prompt-executor-openai-client`
     - `moe.tlaster.koog:prompt-executor-model`
     - `moe.tlaster.koog:http-client-ktor` (already present)
   - On `androidMain` / `jvmMain` (or `configurations.matching { ... }` for Android & JVM configurations, and test Native/wasmJs linkability separately): exclude:
     - `io.ktor:ktor-server-sse`, `io.ktor:ktor-server-cio`, `io.ktor:ktor-server-core`
     - `org.fusesource.jansi:jansi`
     - `moe.tlaster.koog:serialization-jackson`
     - `org.jetbrains.kotlinx:kotlinx-coroutines-jdk9`
     - `org.jetbrains.kotlinx:kotlinx-schema-generator-json`, `org.jetbrains.kotlinx:kotlinx-schema-generator-core`
     - `org.jetbrains.kotlin:kotlin-reflect` (verify no Android runtime dependency still needs it!).
   - Test Native compilation & linking (`:feature:agent:compileKotlinIosArm64`, `:feature:agent:iosSimulatorArm64Test`) and wasmJs compilation (`:feature:agent:compileKotlinWasmJs`) to verify whether Native/wasmJs allow the same exclusions or must keep compile-time KLIBs and rely on DCE.
2. Once `kotlin-reflect` is verified gone from Android runtime classpath, add `"kotlin/**/*.kotlin_builtins"` to Android packaging excludes in `FlareConventionSupport.kt`.

- [ ] **Step 7: Run tests & verify Android release DEX eliminates `kotlin-reflect`, `kotlinx.schema`, `io.ktor.server`, `jansi`**

Run:
```bash
./gradlew :feature:agent:jvmTest :feature:agent:iosSimulatorArm64Test :feature:agent:compileKotlinWasmJs :app:assembleRelease :app:ktlintCheck --stacktrace
```
Verify release DEX & R8 config:
```bash
APK="app/build/outputs/apk/release/app-release.apk"
"$HOME/Library/Android/sdk/cmdline-tools/latest/bin/apkanalyzer" dex packages --proguard-mappings app/build/outputs/mapping/release/mapping.txt "$APK" | grep -E "kotlin\.reflect\.jvm|kotlinx\.schema|io\.ktor\.server" | head -n 20
grep "kotlin-reflect\.pro" app/build/outputs/mapping/release/configuration.txt || echo "Clean: kotlin-reflect.pro gone!"
"$HOME/Library/Android/sdk/cmdline-tools/latest/bin/apkanalyzer" apk file-size "$APK"
```
Expected:
- All `:feature:agent` JVM + iOS tests & wasmJs compile PASS.
- `kotlin.reflect.jvm`, `kotlinx.schema`, `io.ktor.server`, and `kotlin-reflect.pro` are eliminated from Android release APK.
- Android DEX shrinks by ~1.5–1.9 MB raw (~0.8–1.0 MB compressed APK).

- [ ] **Step 8: Commit**

```bash
git add gradle/libs.versions.toml feature/agent build-logic/src/main/kotlin/dev/dimension/flare/buildlogic/FlareConventionSupport.kt
git commit -m "refactor(agent): replace koog-agents umbrella and remove reflective tool schemas"
```

---

### Task 4: `social:misskey` Dead API Interfaces, Unused Methods & DTO Pruning

**Files:**
- Delete: 17 unused API interfaces in `social/misskey/src/commonMain/kotlin/dev/dimension/flare/data/network/misskey/api/` (`AdminApi.kt`, `AppApi.kt`, `AuthApi.kt`, `ChartsApi.kt`, `ClipApi.kt`, `ClipsApi.kt`, `DefaultApi.kt`, `FederationApi.kt`, `FlashApi.kt`, `FlashsApi.kt`, `GalleryApi.kt`, `NonProductiveApi.kt`, `NotificationsApi.kt`, `PagesApi.kt`, `ResetPasswordApi.kt`, `RoleApi.kt`, `WebhooksApi.kt` — verify 0 repo-wide references for each before deleting)
- Modify: the 12 used API interfaces in `social/misskey/src/commonMain/kotlin/dev/dimension/flare/data/network/misskey/api/` (prune unused `suspend fun` methods)
- Delete / Modify: unreachable and oversized DTOs under `social/misskey/src/commonMain/kotlin/dev/dimension/flare/data/network/misskey/api/model/` (including `IUpdateRequest.kt` / `IUpdateRequest.Lang` if unused or convert `lang` to `String?`, and convert pure wire response DTOs from `data class` to `class`)

**Interfaces:**
- Consumes: All call sites in `social/misskey/src/**`, `:shared`, `:app`, `:desktopApp`, `:web-shared`, and tests.
- Produces: Minimal Ktorfit Misskey API interfaces containing only actively used methods and minimal reachable DTOs.

- [ ] **Step 1: Verify exact used Misskey API interfaces & methods across the ENTIRE repository**

Run a Python script scanning ALL `*.kt` files across the entire repo (main + test) outside `social/misskey/.../api/` to produce the exact allowlist of referenced Misskey API interfaces and method names (including `MisskeyService.kt` delegations). Confirm none of the 17 candidate dead interfaces are referenced anywhere.

- [ ] **Step 2: Delete unused Misskey API interfaces and prune unused methods on the 12 active APIs**

1. Delete the 17 completely unused `*Api.kt` files.
2. On each of the remaining 12 active API interfaces (`AccountApi`, `AntennasApi`, `ChannelsApi`, `DriveApi`, `FollowingApi`, `HashtagsApi`, `ListsApi`, `MetaApi`, `MisskeyInstanceAppApi`, `NotesApi`, `ReactionsApi`, `UsersApi`), delete every `suspend fun` method not in the repo-wide allowlist (keeping every method used in main or test code).

- [ ] **Step 3: Iteratively delete unreachable DTO models and slim remaining oversized models**

1. Compute transitive reachability from all remaining Misskey code + tests into `social/misskey/.../api/model/*.kt` and delete all unreachable model files.
2. Inspect the largest surviving DTOs (`IUpdateRequest.kt`, `User.kt`, `MeDetailed.kt`, `Meta200Response.kt`, `MisskeyInstance.kt`, `UsersShow200Response.kt`, `Note.kt`):
   - Remove unused properties/nested enums (e.g., replace giant `IUpdateRequest.Lang` enum with `String?` or drop if `iUpdate` doesn't pass `lang`).
   - For pure network response DTOs in `misskey/api/model/` whose `equals`/`hashCode`/`copy`/destructuring are never called anywhere in main or test code, change `data class` → `class` (verify compilation & tests catch any unexpected `copy`/`equals` call!).

- [ ] **Step 4: Run Misskey tests across JVM, iOS Simulator, and wasmJs + check ktlint & Android release**

Run:
```bash
./gradlew :social:misskey:jvmTest :social:misskey:iosSimulatorArm64Test :social:misskey:compileKotlinWasmJs :app:compileReleaseKotlin :desktopApp:compileKotlin --stacktrace
```
Expected: All compile & PASS with zero warnings (`allWarningsAsErrors = true`).

- [ ] **Step 5: Commit**

```bash
git add social/misskey
git commit -m "refactor(misskey): prune unused Ktorfit APIs, dead DTOs, and response data classes"
```

---

### Task 5: `social:xqt` & `social:bluesky` Dead APIs, DTO Pruning & Lexicon Audit

**Files:**
- Modify: `social/xqt/src/commonMain/kotlin/dev/dimension/flare/data/network/xqt/XQTService.kt` (remove dead delegations: `CardsApi`, `DmApi`, `GuestApi`, `UsersApi` after verifying 0 usages)
- Delete / Modify: `social/xqt/src/commonMain/kotlin/dev/dimension/flare/data/network/xqt/api/**`
- Delete / Modify: `social/xqt/src/commonMain/kotlin/dev/dimension/flare/data/network/xqt/model/**`
- Modify: `social/bluesky/api/lexicon-roots.txt` (if any root is confirmed unused)
- Modify: `app/src/main/keepRules/app.keep` (only if Ktorfit keep rule can be safely narrowed)

**Interfaces:**
- Consumes: All call sites across the entire repo referencing `social/xqt` or `social/bluesky`.
- Produces: Slimmed `XQTService` + Ktorfit APIs + reachable-only slimmed XQT wire DTOs, audited Bluesky lexicon roots.

- [ ] **Step 1: Verify repo-wide usages of XQT APIs, models, and properties**

Run a Python audit scanning ALL `*.kt` files in the entire repository (main + test) outside `social/xqt/.../api/` and `.../model/` to list:
1. Exact used methods per XQT `*Api.kt` file (confirming `CardsApi`, `DmApi`, `GuestApi`, `UsersApi` have 0 call sites outside `XQTService.kt`).
2. Transitive reachability of `social/xqt/.../model/**/*.kt` files after removing dead API methods.
3. For the top ~30 largest surviving response DTOs (`UserLegacy`, `Tweet`, `Community`, `TimelineTwitterList`, `InboxUser`, `InboxTimelineEntry`, `TwitterArticle`, `User`, etc.), list properties never read anywhere in the repo.
4. Check which `xqt/model` `data class`es have zero `.copy(`, destructuring, or equality-assertion usages across main + test code.

- [ ] **Step 2: Prune dead XQT APIs, remove dead delegations in `XQTService.kt`, and delete unreachable models**

1. Remove `CardsApi`, `DmApi`, `GuestApi`, `UsersApi` delegations from `XQTService.kt` and delete those 4 API files.
2. Delete unused `suspend fun` methods from `PostApi.kt`, `TweetApi.kt`, `V11PostApi.kt`, `ListsApi.kt`, `UserListApi.kt`, `V20GetApi.kt`, `OtherApi.kt`.
3. Delete all model files in `social/xqt/.../model/` that are unreachable from remaining APIs and code (verify `legacy/*`, `AudioSpaceByIDResponse.kt`, `FleetlineResponse.kt`, `UpdateAccountSettingsResponse.kt`, etc.).

- [ ] **Step 3: Slim surviving XQT wire DTOs (unused fields & `data class` → `class`)**

1. On the largest surviving response-only DTOs (`UserLegacy`, `Tweet`, `Community`, `TimelineTwitterList`, `InboxUser`, `InboxTimelineEntry`, `TwitterArticle`, etc.), remove deserialized properties that are never read anywhere in main or test code (safe with `ignoreUnknownKeys = true`; do **not** remove fields from request payloads serialized outbound!).
2. Convert pure wire-response DTOs in `social/xqt/.../model/` that never rely on `copy`/structural `equals`/`hashCode`/destructuring from `data class` to `class`.

- [ ] **Step 4: Audit `social/bluesky/api/lexicon-roots.txt` and `app/src/main/keepRules/app.keep`**

1. Check every entry in `social/bluesky/api/lexicon-roots.txt` against actual symbol usages in `social/bluesky/src/` (keeping all directly used APIs and required `defs` records, keeping `generateUnknownsForSealedTypes = true` and `generateUnknownsForEnums = true`). Remove any genuinely unused root and re-run `:social:bluesky:jvmTest` + `:social:bluesky:iosSimulatorArm64Test`.
2. Audit `app/src/main/keepRules/app.keep` (`-keep class de.jensklingenberg.ktorfit.** { *; }`): inspect `de.jensklingenberg.ktorfit` classes kept in `app-release.apk` via `apkanalyzer`; narrow only if it saves meaningful DEX and passes full release verification, otherwise leave as-is with a note.

- [ ] **Step 5: Run tests across JVM, iOS Simulator, wasmJs, and Android Release**

Run:
```bash
./gradlew :social:xqt:jvmTest :social:xqt:iosSimulatorArm64Test :social:xqt:compileKotlinWasmJs :social:bluesky:jvmTest :social:bluesky:iosSimulatorArm64Test :app:assembleRelease :app:ktlintCheck --stacktrace
```
Expected: All compile & PASS with zero warnings; `dev.dimension.flare.data.network.xqt` and `misskey` DEX sizes drop substantially in `apkanalyzer dex packages`.

- [ ] **Step 6: Commit**

```bash
git add social/xqt social/bluesky app/src/main/keepRules/app.keep
git commit -m "refactor(xqt,bluesky): prune unused APIs, dead DTOs, and response data classes"
```

---

### Task 6: iOS `apple-shared` Export Narrowing, `@HiddenFromObjC` & SKIE Tuning

**Files:**
- Modify: `apple-shared/build.gradle.kts`
- Modify: non-Swift-facing public declarations across `shared/src/**`, `feature/plugin/src/**`, `feature/agent/src/**`, `feature/subscription/src/**`, `feature/login-api/src/**`, `feature/login/src/**`, `feature/tab/src/**`, `social/{bluesky,mastodon,misskey,nostr,xqt}/src/**` (add `@HiddenFromObjC`)
- Create: `appleApp/iosControllerTests/AppleKoinResolutionTests.swift` (runs inside `Flare.app` `TEST_HOST` where `KotlinSharedUI` and `AppleKoinApplication` are loaded, verifying Koin DI resolves services from non-exported `fanbox`/`pixiv`/`vvo` modules!)

**Interfaces:**
- Consumes: Complete inventory of Kotlin types referenced by Swift in `appleApp/{ios,macos,Shared,iosTests,iosControllerTests,macosTests}/**/*.swift`.
- Produces: Slimmed `KotlinSharedUI.framework` exporting only Swift-consumed types (`KotlinSharedUI.h` target: `< 900` ObjC interfaces/protocols down from `2,059`), with `social.fanbox`, `social.pixiv`, and `social.vvo` moved to `implementation(...)` (not `export(...)`).

- [ ] **Step 1: Generate an exact Swift-consumption allowlist across ALL `appleApp` targets (including tests)**

Run a Python script scanning ALL `*.swift` files in `appleApp/` (including `ios`, `macos`, `Shared`, `iosTests`, `iosControllerTests`, `macosTests`, `iosUITests`, `iosMediaUITests`) to build the exact set of Kotlin types, superinterfaces, sealed subtypes, method parameter/return types, and companion/object members actually referenced by Swift.
Confirm `social.fanbox`, `social.pixiv`, and `social.vvo` have **0** Swift references (including tests).

- [ ] **Step 2: Stop exporting `fanbox`, `pixiv`, and `vvo` in `apple-shared/build.gradle.kts`**

In `apple-shared/build.gradle.kts`:
- Remove `projects.social.fanbox`, `projects.social.pixiv`, and `projects.social.vvo` from `commonExportedProjects` (so `export(...)` is no longer called on them).
- Change their `commonMain` dependencies from `api(...)` to `implementation(...)`.
- Confirm `AppleKoinApplication` still registers their `@Configuration`/`@Module` Koin bindings (verify via Koin generated code and Step 5 runtime test!).

- [ ] **Step 3: Annotate non-Swift-facing public types with `@HiddenFromObjC` in highest-impact packages**

Using the allowlist from Step 1 (plus transitive closure of types appearing in public signatures of Swift-consumed types!), apply `@HiddenFromObjC` (already globally opted in via `FlareConventionSupport.kt`) systematically to non-Swift-facing `public` classes, interfaces, objects, and top-level functions in order of measured iOS bridge impact:
1. `feature/plugin` (`315` unused public types; currently generates **1.50 MB** of ObjC bridge code alone!): annotate non-Swift-facing types in `wire`, `manifest`, `login`, `host`, `lifecycle`, `runtime`, `storage`, `github`, `installer`, `marketplace`, `development`, `abi`, `adapter` while keeping every Swift-referenced type (`PluginAppleFacadeV1`, `PluginExtensionFacadeV1`, `PluginExtensionAccountItemV1`, `PluginExtensionActionItemV1`, UI widget types, etc.) exported!
2. `shared` (`448` unused public types): annotate non-Swift-facing types in `data.datasource.*`, `data.repository.*`, `data.database.*`, `data.network.*`, `data.model.*`, `data.datastore.*`, `data.translation.*`, `common.*`, `di.*`, and Android/Desktop-only presenters/models.
3. Remaining exported `social/*` (`bluesky`, `mastodon`, `misskey`, `nostr`, `xqt`) & `feature/*` (`agent`, `subscription`, `login-api`, `login`, `tab`): annotate internal/cross-module public classes (datasources, services, repositories, Koin modules) that Swift never touches. Also evaluate whether any of `mastodon`/`nostr`/`xqt` can drop `export(...)` completely if their 1–2 Swift types can be cleanly re-exported or kept via `@HiddenFromObjC`.

- [ ] **Step 4: Tune SKIE package features in `apple-shared/build.gradle.kts`**

Audit `apple-shared/build.gradle.kts` `skie { features { ... } }`:
- Keep `enableFlowCombineConvertorPreview = true` and `DefaultArgumentInterop.Enabled(false)`.
- Inspect SKIE-generated Swift files under `apple-shared/build/skie/` after Step 3; disable `FlowInterop` / `SuspendInterop` / `EnumInterop` / `SealedInterop` on any non-UI/internal packages that still appear in SKIE output but are never awaited/switched in Swift.

- [ ] **Step 5: Add Koin DI verification test and run iOS + macOS + Kotlin test suites**

1. Add a test in `appleApp/iosControllerTests` (or `apple-shared` `iosSimulatorArm64Test`) asserting that after `AppleKoinApplication` starts, platform services/datasources for the non-exported `fanbox`, `pixiv`, and `vvo` modules are still registered and resolvable in Koin.
2. Run Kotlin tests & ktlint:
```bash
./gradlew :apple-shared:compileKotlinIosArm64 :apple-shared:compileKotlinMacosArm64 :app:ktlintCheck :desktopApp:ktlintCheck --stacktrace
```
3. Regenerate Xcode project and run Apple builds/tests:
```bash
xcodegen generate --spec appleApp/project.yml
./gradlew --stop
./gradlew :apple-shared:linkReleaseFrameworkIosArm64 --no-daemon --stacktrace "-Dorg.gradle.jvmargs=-Xmx8G -Dfile.encoding=UTF-8"
```
Verify `KotlinSharedUI.h` exported count and framework size:
```bash
grep -c "^@interface\|^@protocol" apple-shared/build/bin/iosArm64/releaseFramework/KotlinSharedUI.framework/Headers/KotlinSharedUI.h
ls -lh apple-shared/build/bin/iosArm64/releaseFramework/KotlinSharedUI.framework/KotlinSharedUI
```
4. Build and run iOS simulator tests (`iOSTests`, `TimelineControllerTests`) and macOS tests (`MacTimelineTests`) to confirm zero Swift compile errors or runtime DI issues.

Expected:
- `KotlinSharedUI.h` drops from `2,059` interfaces/protocols to `< 900` (with zero Swift compile breaks across iOS + macOS + all test targets).
- `KotlinSharedUI` framework binary shrinks substantially (target: ~8–15 MB saved in final stripped `Flare` executable).
- All Koin resolution, iOS, macOS, and Kotlin tests PASS.

- [ ] **Step 6: Commit**

```bash
git add apple-shared shared feature social appleApp
git commit -m "refactor(apple): narrow KotlinSharedUI exports and hide internal APIs from ObjC"
```

---

### Task 7: iOS Xcode Release Settings, `FirebaseAnalyticsCore` & sRGB Icon Asset Optimization

**Files:**
- Modify: `appleApp/project.yml`
- Modify: `appleApp/ios/Assets.xcassets/app_icon_preview_*.imageset/*.png` (8 wide-gamut PNGs → sRGB 8-bit, keep `256×256`)
- Modify: `appleApp/ios/Assets.xcassets/AppIcon_*.appiconset/*.png` (wide-gamut PNGs → sRGB 8-bit, keep `256×256`)

**Interfaces:**
- Consumes: `appleApp/Shared/Firebase/FirebaseBootstrap.swift` (`import FirebaseAnalytics`, `Analytics.setAnalyticsCollectionEnabled(true)`), `SplashScreen.storyboard`, `AppIconOption.swift`.
- Produces: Optimized Release settings in `appleApp/project.yml`, `FirebaseAnalyticsCore` linkage (no `GoogleAdsOnDeviceConversion`), and sRGB 8-bit icon/preview PNGs with no redundant `ARGB-16` renditions in `Assets.car`.

- [ ] **Step 1: Switch `FirebaseAnalytics` → `FirebaseAnalyticsCore` and tune Release settings in `appleApp/project.yml`**

In `appleApp/project.yml`:
1. In `targetTemplates.FirebaseOptionalApp.dependencies`, change `product: FirebaseAnalytics` to `product: FirebaseAnalyticsCore`.
2. In `settings.configs.Release`, add:
   - `SWIFT_OPTIMIZATION_LEVEL: -Osize`
   - `GCC_OPTIMIZATION_LEVEL: s`
   - `ASSETCATALOG_COMPILER_OPTIMIZATION: space`
3. Check why `OTHER_LDFLAGS` expanded to `-ObjC -ObjC` on `iOS` (inspect `xcodebuild -showBuildSettings` after `xcodegen` — likely inherited from SwiftPM/Firebase wrapper + `iOS` target setting); deduplicate so `-ObjC` is present cleanly once (keeping `-ObjC` active so Firebase/Crashlytics/ObjC categories load reliably).
4. Evaluate `LLVM_LTO: YES_THIN` and `SWIFT_REFLECTION_METADATA_LEVEL: without-names` (on Release config):
   - First check codebase for any `Mirror(` or Swift runtime reflection usages in `appleApp/ios`, `appleApp/macos`, `appleApp/Shared`.
   - Build Release + run `iOSTests`, `TimelineControllerTests`, and `MacTimelineTests` with each flag; keep only flags that pass all tests cleanly and yield verified binary size savings.

- [ ] **Step 2: Normalize Display P3 icon & preview PNGs to sRGB 8-bit (keeping `256×256`)**

1. Inspect color profiles of all PNGs in `appleApp/ios/Assets.xcassets/app_icon_preview_*.imageset/` and `appleApp/ios/Assets.xcassets/AppIcon_*.appiconset/` using `sips -g profile -g pixelWidth -g pixelHeight`.
2. Convert wide-gamut / Display P3 PNGs to standard sRGB 8-bit PNG using `sips --matchTo /System/Library/ColorSync/Profiles/sRGB\ Profile.icc` (preserving exact `256×256` dimensions and alpha channel; verify with `file` and `sips` that dimensions remain `256×256` RGBA and no visual corruption occurred).
3. Test `actool --optimization space` on `appleApp/ios/Assets.xcassets` + `appleApp/ios/AppIcon.icon` and inspect `assetutil --info` on the compiled `Assets.car` to confirm **0** `ARGB-16` renditions remain for `app_icon_preview_*` and `AppIcon_*`!
4. Audit `appleApp/ios/Assets.xcassets` and `appleApp/Shared/FlareAppleResource/Resources/FontAwesome.xcassets` (`893 KB` compiled) for any unused assets or unnecessary color profiles, and confirm `AppIcon.icon` itself is untouched and compiles cleanly.

- [ ] **Step 3: Regenerate Xcode project, build iOS & macOS Release, and run Apple test suites**

Run:
```bash
xcodegen generate --spec appleApp/project.yml
cd appleApp
xcodebuild build -project Flare.xcodeproj -scheme iOS -configuration Release -destination "generic/platform=iOS" -derivedDataPath build/DerivedData -disableAutomaticPackageResolution -skipPackageUpdates -skipPackagePluginValidation -skipMacroValidation GRADLE_JVM_ARGS="-Xmx8G -Dfile.encoding=UTF-8" CODE_SIGNING_ALLOWED=NO
```
Verify:
- `GoogleAdsOnDeviceConversion.framework` is **absent** from `Flare.app/Frameworks/` and `Release-iphoneos/`.
- `Assets.car` drops from `8.66 MB` down to `~6.0–6.6 MB`.
- `Flare` stripped executable drops further from `-Osize` + `FirebaseAnalyticsCore` (+ LTO / reflection level if enabled).
- Run `iOSTests`, `TimelineControllerTests`, and `MacTimelineTests` (and verify `macOS` Release build succeeds with `FirebaseAnalyticsCore`).

- [ ] **Step 4: Commit**

```bash
git add appleApp/project.yml appleApp/ios/Assets.xcassets
git commit -m "chore(apple): optimize Release flags, switch to FirebaseAnalyticsCore, and normalize icon PNGs to sRGB"
```

---

### Task 8: Full Cross-Platform Regression Verification & Final Size Report

**Files:**
- Modify: `docs/superpowers/specs/2026-12-25-app-size-reduction-design.md` (append Section 8 with final verified before/after size comparison table)

**Interfaces:**
- Consumes: Completed Tasks 1–7.
- Produces: Passing full CI-equivalent test suite (Android, F-Droid FOSS, Desktop, iOS, macOS) and verified before/after size metrics.

- [ ] **Step 1: Run full Kotlin, Android, Desktop, and lint checks**

Run:
```bash
./gradlew :app:ktlintCheck :desktopApp:ktlintCheck --stacktrace
./gradlew allTests :desktopApp:test -x wasmJsBrowserTest --stacktrace
./gradlew :app:assembleRelease :app:bundleRelease :app:check :app:lint -x ktlintCheck --stacktrace
```
Expected: All PASS with zero errors or warnings.

- [ ] **Step 2: Verify F-Droid Non-FOSS stripping compatibility**

Run the `.github/scripts/check_fdroid_nonfoss_pr.sh` contract check (or verify `sed -e '/START Non-FOSS component/,/END Non-FOSS component/d' app/build.gradle.kts` produces valid Kotlin Gradle syntax without breaking our edits).
Expected: Clean pass.

- [ ] **Step 3: Run full iOS & macOS Release builds and Apple test suites**

Run:
```bash
xcodegen generate --spec appleApp/project.yml
./gradlew --stop
cd appleApp
xcodebuild build -project Flare.xcodeproj -scheme iOS -configuration Release -destination "generic/platform=iOS" -derivedDataPath build/DerivedData -disableAutomaticPackageResolution -skipPackageUpdates -skipPackagePluginValidation -skipMacroValidation GRADLE_JVM_ARGS="-Xmx8G -Dfile.encoding=UTF-8" CODE_SIGNING_ALLOWED=NO
xcodebuild build -project Flare.xcodeproj -scheme macOS -configuration Release -destination "generic/platform=macOS" -derivedDataPath build/DerivedData -disableAutomaticPackageResolution -skipPackageUpdates -skipPackagePluginValidation -skipMacroValidation GRADLE_JVM_ARGS="-Xmx8G -Dfile.encoding=UTF-8" CODE_SIGNING_ALLOWED=NO
```
Plus run simulator `iOSTests`, `TimelineControllerTests`, and `MacTimelineTests`.
Expected: All builds and tests PASS.

- [ ] **Step 4: Measure final Android & iOS sizes using identical baseline scripts and record results**

Measure and compare against the 2026-12-25 baseline:
- Android `app-release.apk` file size, `apkanalyzer apk download-size`, `*.dex` raw/compressed, `lib/`, `resources.arsc`, `assets/`, and AAB single-device (`arm64-v8a` + 1 locale) estimate.
- iOS stripped `Flare` executable raw/deflate, `__TEXT,__text`, `__DATA_CONST,__const`, `__swift5_*`, `KotlinSharedUI.h` exported count, `Assets.car`, `*.lproj`, total installed `Flare.app`, and zipped IPA estimate.
Append Section 8 ("Measured Results") to `docs/superpowers/specs/2026-12-25-app-size-reduction-design.md`.

- [ ] **Step 5: Commit final verification metrics**

```bash
git add docs/superpowers/specs/2026-12-25-app-size-reduction-design.md
git commit -m "docs(spec): record final verified Android and iOS app size reductions"
```
