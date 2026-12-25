# Flare Android & iOS App Size Reduction Design

**Date:** 2026-12-25
**Branch:** `reduce_app_size`
**Status:** Approved

---

## 1. Intent & Measured Baseline

Flare is a Kotlin Multiplatform (KMP) social client shipping Android (Jetpack Compose), iOS/macOS (native Swift/SwiftUI + static `KotlinSharedUI.framework` via SKIE), Desktop (Compose Multiplatform), and Web. Over time, transitive umbrella dependencies, broad KMP-to-ObjC exports, auto-generated network APIs/models, duplicated Compose string resources, and unoptimized Xcode Release settings have inflated both mobile binaries.

The goal is a **medium-to-deep structural size reduction** for both Android and iOS **without sacrificing features, visual quality, or maintainability**.

### Baseline Measurements (2026-12-25, commit `c199c160f`)

> **Android variant note:** Local release measurements were taken without `app/google-services.json` (FOSS release variant). The Google Play release variant adds Firebase Analytics, Crashlytics, and ML Kit GenAI on top of this baseline.

| Artifact | Compressed (Download est.) | Uncompressed (Installed) | Primary Contributors |
| --- | --- | --- | --- |
| **Android Universal APK** (`app-release.apk`) | **23.5 MB** (Play est. 19.3 MB) | **36.28 MB** | `*.dex` 9.93 MB cmp / 21.69 MB raw; `lib/` 10.24 MB (uncompressed, 7 ABIs); `resources.arsc` 2.40 MB; `assets/` 0.35 MB / 1.22 MB |
| **Android AAB (Play `arm64-v8a` + 1 locale est.)** | **~12.5 MB** | **~26 MB** | `*.dex` 9.93 MB cmp; `lib/arm64-v8a` 1.85 MB cmp (2.53 MB raw); `assets/` 0.35 MB cmp; `resources` ~0.2 MB |
| **iOS Release `Flare.app`** (`arm64`, after `strip -u -r`) | **~34.3 MB** (IPA zip est.; FairPlay `__TEXT` encryption increases real App Store download) | **~89.4 MB** | Main executable `Flare` 76.01 MB raw / 23.95 MB deflate (`__TEXT,__text` 57.19 MB, `__DATA_CONST,__const` 12.13 MB); `Assets.car` 8.66 MB / 8.54 MB zip; `*.lproj` 3.31 MB / 1.25 MB zip; `FlareAppleResource.bundle` 0.87 MB / 0.39 MB zip |

### Key Measured Hotspots

- **Android DEX (`18.40 MB` class bytes, 101,310 methods, 25,778 classes):**
  - `dev.dimension.flare`: `8.90 MB` (`data.network` `2.04 MB`, `compose.ui.String*` `1.14 MB`, `ui.screen` `1.06 MB`, `feature.plugin` `0.88 MB`, `data.datasource` `0.78 MB`, `feature.agent` `0.41 MB`)
  - `koog-agents` umbrella footprint: `kotlin.reflect` `926 KB` (plus `kotlin-reflect.pro`'s `-keep class kotlin.Metadata { *; }`), `ai.koog` `491 KB`, `kotlinx.schema` `249 KB`, `io.ktor.server` `189 KB` (**~1.85 MB** total)
  - Bluesky Lexicons (`app.bsky` + `chat.bsky` + `sh.christian.ozone` + `com.atproto`): `896 KB`
- **Android Native / Resources / Packaging:**
  - `net.java.dev.jna:jna@aar`: **0 classes in DEX**, ships **903 KB** of `libjnidispatch.so` across 7 ABIs (including obsolete `mips`, `mips64`, `armeabi`)
  - `org.fusesource.jansi`: **0 classes in DEX**, ships **~400 KB raw / 111 KB cmp** of Windows `.dll` and macOS `.jnilib` binaries
  - `resources.arsc` (`2.40 MB`): includes **112 locale configs** (Flare only translates 30 locales + default)
  - `assets/composeResources`: `1.20 MB raw / 0.35 MB cmp` across 32 locales (cannot be locale-split by Play)
- **iOS Binary (`76.01 MB` stripped) & Assets (`8.66 MB`):**
  - `KotlinSharedUI` accounts for **~72% (~55+ MB)** of the executable (`41.37 MB` of `57.19 MB` `__TEXT,__text` + `~11 MB` `__DATA_CONST,__const` + `~1.7 MB` ObjC metadata).
  - `apple-shared` exports all 15 Gradle modules (`1,995` Swift-visible types; only `827` / `41.5%` referenced in non-test Swift). `_objc2kotlin_` + `_kotlin2objc_` bridges alone consume **4.88 MB `__text`** (`feature.plugin` alone is `1.50 MB`).
  - `data.network.*` consumes **8.59 MB `__text`** (`xqt` `3.79 MB`, `misskey` `1.78 MB`, `vvo` `0.73 MB`, `mastodon` `0.71 MB`).
  - `koog` + `kotlinx.schema` + `io.ktor.server/openapi` consume **3.44 MB `__text`** (+ metadata ~4.5+ MB).
  - `Assets.car` is **8.66 MB / 8.54 MB zip**: `AppIcon.icon` compatibility bitmaps (`5.71 MB`), 9 alternate icons (`~2.0 MB`), 10 `app_icon_preview_*` PNGs (`~0.95 MB`).
  - Xcode Release uses `-O` (not `-Osize`), omits `ASSETCATALOG_COMPILER_OPTIMIZATION = space`, duplicates `-ObjC`, and links full `FirebaseAnalytics` (pulling `GoogleAdsOnDeviceConversion.framework` 5.0 MB static lib + `abseil` C++ `264 KB __text`).
  - Note: On iOS, `sqlite3.o` (`2.32 MB` inside `KotlinSharedUI`) links **0 KB** into `Flare` because `-lsqlite3` resolves to `/usr/lib/libsqlite3.dylib`.

---

## 2. Goals, Non-Goals, and Anti-Goals

### Goals
- Substantially reduce **both** Android (Universal APK & Google Play AAB single-device download) and iOS (stripped `.app` install size & App Store IPA/FairPlay download size).
- Keep all product features, supported social platforms, localizations, and visual polish intact.
- Improve build/link health as a natural side effect (smaller Kotlin/Native export graph and fewer dead generated Ktorfit/DTO classes).
- Verify every workstream with before/after size measurements and full automated test suites.

### Non-Goals (Explicitly Deferred Unless Revisited Later)
- Removing `sqlite-bundled` on Android (preserves FTS5 trigram offline search across all Android API 26+ devices).
- Replacing iOS 26 Liquid Glass `AppIcon.icon` with a flat PNG `AppIcon.appiconset`.
- Replacing Nostr's `quartz` library or maintaining a custom `secp256k1` native build with smaller precomputed tables.
- Dropping `x86`/`x86_64` ABIs or restructuring F-Droid distribution into per-ABI APKs.
- Removing or rewriting Koog (`moe.tlaster.koog`) out of `:feature:agent`.
- Changing Desktop (`:desktopApp`) or Web (`:web`) user-facing features or distribution formats.

### Anti-Goals (Failure Conditions Even If Size Drops)
- Breaking F-Droid FOSS builds (violating `.github/workflows/fdroid-nonfoss-check.yml` or `START/END Non-FOSS component` markers in `app/build.gradle.kts` / `apple-shared/build.gradle.kts`).
- Breaking Kotlin/Native framework linking under `koin-compiler-plugin 1.2.1` (must not upgrade `koin-compiler-plugin` beyond `1.2.1` or break Koin `@Configuration`/`@Module` component scanning across modules).
- Runtime crashes due to missing R8 rules, missing ObjC categories (Firebase/Crashlytics), missing Swift reflection metadata, or missing localized strings on Android/Desktop/iOS.
- Introducing duplicate string maintenance burdens (Android and Desktop strings in `compose-ui` must remain backed by a single XML source of truth per locale).

---

## 3. Constraints

1. **Compiler & Lint Hygiene:** All Kotlin modules enforce `allWarningsAsErrors = true` and `ktlintCheck`. Generated sources and refactored code must compile cleanly with zero warnings.
2. **FOSS / Play Split:** `app/build.gradle.kts` and `apple-shared/build.gradle.kts` contain `// START Non-FOSS component` / `// END Non-FOSS component` blocks stripped by F-Droid prebuild scripts. Any edits near those blocks must preserve F-Droid stripping cleanly.
3. **Koin Compiler Plugin Pin:** `koin-plugin = "1.2.1"` is pinned due to Native framework linking bugs in `1.2.2–1.2.4`. All KMP export changes must work with `1.2.1` and `kotlin = "2.4.21"`.
4. **XcodeGen Source of Truth:** `appleApp/project.yml` is the source of truth for `appleApp/Flare.xcodeproj` (which is gitignored). All Apple build setting, dependency, and resource changes must be made in `appleApp/project.yml` and regenerated with `xcodegen`.
5. **Cross-Platform Shared Modules:** `:shared`, `:feature:*`, and `:social:*` are also consumed by `:desktopApp` (JVM), `:apple-shared` (iOS + macOS), and (for several modules) `:web-shared` (wasmJs). API/DTO deletions and Koog dependency changes must keep JVM, macOS, and wasmJs compiling and passing tests.

---

## 4. Approaches Considered

| Approach | Summary | Trade-Offs | Outcome |
| --- | --- | --- | --- |
| **Approach 1: No-Compromise Deep Structural Slimming** | Full cleanup across build config, dead deps, `koog` submodule split + reflection removal, `compose-ui` Android native strings, `misskey`/`xqt`/Bluesky API & DTO pruning, `apple-shared` export narrowing + `@HiddenFromObjC`, and Xcode `-Osize` / `FirebaseAnalyticsCore` / icon preview optimization. | Zero feature/UX degradation, low long-term maintenance cost, substantial cuts on both platforms (est. Android APK `23.5 → ~17–18 MB`, Play `~12.5 → ~9–10 MB`; iOS installed `~89.4 → ~60–68 MB`, IPA `~34.3 → ~22–26 MB`). Higher engineering/testing scope. | **Selected** |
| **Approach 2: Extreme Slimming (with Product/Maintenance Trade-Offs)** | Approach 1 plus dropping Android `sqlite-bundled` (FTS5 fallback on older devices), abandoning iOS 26 `.icon` Liquid Glass icon, replacing `quartz`/`secp256k1`, and Android ABI filtering/splits. | Larger raw cuts (Android Play `~7–8 MB`, iOS IPA `~16–20 MB`), but compromises iOS 26 icon fidelity, older-Android search performance, and Nostr crypto/protocol maintainability. | Rejected (defer individual items unless post-Approach-1 measurements warrant revisiting) |
| **Approach 3: Light Config & Dependency Cleanup Only** | Only build flags and trivial dependency removals (`jna`, `media3-ui`, `ui-tooling`, `localeFilters`, `koog` submodules, Xcode `-Osize`, removing 3 unused `social` exports). | Minimal code churn and lowest risk, but leaves >50% of recoverable size untouched on both Android (`compose-ui` 1.14 MB DEX, `kotlin-reflect` 926 KB, DTO bloat) and iOS (`@HiddenFromObjC` / export DCE, `xqt`/`misskey` 5.5 MB `__text`). | Rejected (does not meet user's goal of medium-to-deep structural slimming) |

---

## 5. Detailed Design (Six Workstreams)

Each workstream is self-contained enough to be implemented, verified, and measured independently in sequence, allowing exact per-workstream size attribution.

### Workstream 1: Android Dead Dependencies, Packaging Hygiene & Locale Filtering

**Target savings:** ~1.8–2.5 MB Universal APK (~0.3–0.6 MB Play `arm64-v8a` download).

1. **Remove unused dependencies (`app/build.gradle.kts`, `compose-ui/build.gradle.kts`, `gradle/libs.versions.toml`):**
   - Remove `implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")` from `app/build.gradle.kts` (0 JNA classes in release DEX; drops 903 KB across 7 ABIs including `mips`, `mips64`, `armeabi`). Verify Nostr relay editing and signing work on Android (uses `fr.acinq.secp256k1` JNI, not JNA).
   - Remove `ui-tooling` from `libs.bundles.compose` in `gradle/libs.versions.toml` (`app/build.gradle.kts` already declares `debugImplementation(libs.ui.tooling)`). Confirm `androidx.compose.ui.tooling.PreviewActivity` is no longer present in release APK/manifest.
   - Remove `media3-ui` from `libs.bundles.media3` (only `media3-ui-compose` is imported anywhere in `:app` and `:compose-ui`; confirm no XML layout references `PlayerView` or `media3-ui` views).
2. **Packaging resource exclusions (`build-logic/.../FlareConventionSupport.kt`):**
   - Consolidate the duplicate `packaging { resources { excludes ... } }` blocks in `FlareAndroidApplicationSpec` into one clean block and exclude non-Android desktop/metadata artifacts:
     - `org/fusesource/jansi/**` (Windows `.dll` & macOS `.jnilib` — also eliminated upstream by Workstream 3, excluded here as defense in depth)
     - `META-INF/native-image/**`
     - `META-INF/androidx/**/LICENSE.txt`, `META-INF/*LICENSE*`, `META-INF/DEPENDENCIES`, `META-INF/*.version` (only non-runtime license/build metadata; keep `META-INF/services/**` untouched!)
     - `kotlin/**/*.kotlin_builtins` (if `kotlin-reflect` is removed in Workstream 3; verify no runtime dependency on `.kotlin_builtins`).
   - *(Engineering call)* Exclude `META-INF/services/**` is strictly **forbidden** because ServiceLoader/Ktor/Coroutines/Room may rely on service files.
3. **Restrict `resources.arsc` locales (`build-logic/.../FlareConventionSupport.kt`):**
   - Configure `androidResources { localeFilters += ... }` dynamically (or from the exact list of `app/src/main/res/values-*` directories) to match Flare's 30 translated locales plus default English (`en`), stripping the ~80 unused library locales (Material/AndroidX/Media3) from `resources.arsc`.
   - Verify BCP-47 tag mapping for legacy Android qualifiers (`iw-rIL` → `he-IL` / `iw-rIL`, `no-rNO` → `nb`/`no`, `sr-rSP`, `zh-rCN`, `zh-rTW`) using `apkanalyzer resources configs --type string` on the built APK to ensure **zero** of Flare's 30 supported locales are dropped.
   - Keep `generateLocaleConfig = true` and verify generated `_generated_res_locale_config.xml` still matches all supported app locales.

---

### Workstream 2: `compose-ui` Native Android String Resolution

**Target savings:** **~1.14 MB raw DEX** (`String0..6_commonMainKt` eliminated) + **~1.20 MB raw / ~0.35 MB compressed `assets/composeResources`** on Android.

**Problem:** `:compose-ui` targets `ANDROID` and `JVM` (Desktop). Its 605 strings across 32 locales in `compose-ui/src/commonMain/composeResources/values*/strings.xml` are compiled by Compose Multiplatform into 7 generated `String*.commonMain.kt` accessor files (1.14 MB DEX on Android) plus 32 `.cvr` asset files (1.20 MB raw, unsplittable by Play). Neither `:app` nor `:desktopApp` imports `dev.dimension.flare.compose.ui.Res`; only `:compose-ui/src/commonMain` itself (505 unique keys) uses it. Across the 107 keys overlapping with `app/src/main/res/values*/strings.xml`, English strings match 100%, while non-English translations diverge across 29 locales (including a corrupted `tr-rTR` string in `:compose-ui`).

**Design:**
1. **Reconcile 107 Overlapping Translations (`:app` Authoritative) *(User decision)*:**
   - Synchronize the 107 overlapping string keys in `compose-ui`'s localized XML files across all 29 non-English locales using `app/src/main/res/values*/strings.xml` as the authoritative source (leaving non-overlapping `:compose-ui` keys untouched). This eliminates Android/Desktop copy divergence on shared keys, fixes the corrupted `tr-rTR` translation, and makes direct AAPT2 resource merging cleanly deterministic without key prefixing.
2. **Single XML Source of Truth *(Engineering call)*:**
   - Keep the XML string files in a shared directory (either keep `compose-ui/src/commonMain/composeResources` if we disable Compose resource generation on Android, OR move the XML files to a neutral directory such as `compose-ui/src/strings` and wire it as:
     - `jvmMain` Compose Multiplatform `customDirectory` (so Desktop continues generating `Res.string.*` with zero behavior change), AND
     - `android` library `res.srcDirs` (so Android compiles the exact same `values*/strings.xml` into native `dev.dimension.flare.compose.ui.R.string.*` via AAPT2, allowing Google Play per-locale delivery and deduplicating the 107 overlapping keys with `:app` at merge time).
   - Update `desktopApp/build.gradle.kts` (line 168, which reads `compose-ui/src/commonMain/composeResources` to build macOS `CFBundleLocalizations`) to reference the chosen directory path if moved.
   - Verify all 32 `values*/strings.xml` files in `compose-ui` pass AAPT2 compilation cleanly (check escaping of apostrophes/quotes/format args, and ensure `sr-rSP` / `no-rNO` / `iw-rIL` folder qualifiers are valid for AAPT2).
3. **Generated Thin `expect`/`actual` String Key API inside `:compose-ui` *(Engineering call)*:**
   - Add a small Gradle code-generation task in `compose-ui/build.gradle.kts` (reading `values/strings.xml` keys) that generates:
     - `commonMain`: an `enum class ComposeUiString` (or `value class` / `object ComposeUiStrings` constants) + `@Composable internal expect fun composeString(key: ComposeUiString): String` and `@Composable internal expect fun composeString(key: ComposeUiString, vararg formatArgs: Any): String` (plus suspend `getComposeString(...)` if any non-composable call site exists — builder to check all 558 references).
     - `androidMain`: maps directly to `R.string.<name>` via a generated `IntArray` / `when` or `actual object` holding `Int` resource IDs (zero lambdas, zero `StringResource` objects, tiny ~10 KB DEX!), calling `androidx.compose.ui.res.stringResource(id)` / `stringResource(id, *formatArgs)`.
     - `jvmMain`: maps to Compose Multiplatform's `Res.string.<name>`, calling `org.jetbrains.compose.resources.stringResource(...)`.
   - Remove `implementation(compose("org.jetbrains.compose.components:components-resources"))` from `commonMain` in `compose-ui/build.gradle.kts` and move it to `jvmMain` ONLY (confirming `:compose-ui` has no non-string Compose resources like drawables/fonts).
   - Update call sites inside `compose-ui/src/commonMain` (and `compose-ui/src/jvmTest`) from `stringResource(Res.string.foo)` to `composeString(ComposeUiStrings.foo)`.
4. **Verification:** Confirm `app-release.apk` contains **0** `dev.dimension.flare.compose.ui.String*` DEX classes and **0** `assets/composeResources/**` entries, while both Android UI tests and `:desktopApp:test` / `:compose-ui:jvmTest` pass.

---

### Workstream 3: `feature:agent` Koog Submodule Split & Reflection / Ktor-Server Elimination

**Target savings:** **~1.5–1.85 MB raw DEX on Android** (plus `@Metadata` removal across classes) and **~2.0–3.5 MB `__text` (+ metadata) on iOS**.

**Measured Dependency Facts:**
- `feature/agent` currently depends on `moe.tlaster.koog:koog-agents:1.3.0`, which pulls in 9 LLM provider clients, OpenTelemetry, Snapshot, Tokenizer, Trace, Embeddings, RAG, Prompt Cache, and MCP metadata.
- `feature/agent` code only imports classes from: `agents-core`, `agents-features-event-handler`, `agents-features-memory`, `prompt-executor-openai-client`, `prompt-executor-model`, and `http-client-ktor`.
- However, `agents-core-android` itself transitively pulls in:
  1. `io.ktor:ktor-server-sse`, `io.ktor:ktor-server-cio`, `io.ktor:ktor-server-core` → `org.fusesource.jansi:jansi`, `com.typesafe:config` (used only by Koog's unused remote debugger server).
  2. `moe.tlaster.koog:serialization-jackson` → Jackson + `kotlin-reflect`.
  3. `org.jetbrains.kotlinx:kotlinx-coroutines-jdk9` → `kotlinx-coroutines-reactive` + `reactive-streams`.
  4. `moe.tlaster.koog:agents-tools` → `kotlinx-schema-generator-json` + `kotlin-reflect` (triggered at runtime because Flare's tools extend `SimpleTool(argsType, name, desc)` which delegates to `Tool(..., JsonSchemaConfig)`).

**Design:**
1. **Replace `koog-agents` Umbrella with Exact Submodules (`gradle/libs.versions.toml`, `feature/agent/build.gradle.kts`):**
   - Replace `libs.koog.agents` with explicit dependencies on `moe.tlaster.koog:agents-core`, `moe.tlaster.koog:agents-features-event-handler`, `moe.tlaster.koog:agents-features-memory`, `moe.tlaster.koog:prompt-executor-openai-client`, `moe.tlaster.koog:prompt-executor-model`, and `moe.tlaster.koog:http-client-ktor`.
2. **Eliminate Reflective Schema Generation (`SimpleTool` → Non-Reflective `ToolDescriptor`):**
   - Inspect all `SimpleTool<Args>` subclasses in `feature/agent/src/commonMain` (and tests) and introduce an internal base class `FlareTool<TArgs>` extending `ai.koog.agents.core.tools.Tool<TArgs, String>(argsType, typeToken<String>(), descriptor)` using `Tool`'s direct `ToolDescriptor` constructor (confirmed present in `agents-tools:1.3.0`).
   - Build `ToolDescriptor` **without `kotlin-reflect` or `kotlinx-schema-generator-json`**, either from `kotlinx.serialization.descriptors.SerialDescriptor` (reading `@SerialName` and `@LLMDescription` or a lightweight custom `@ToolParamDescription` / explicit parameter helper — note: `kotlinx.serialization` preserves custom `@SerialInfo` annotations inside `SerialDescriptor.getElementAnnotations(i)` on ALL KMP targets including Android without reflection and iOS Native!) or via a small typed DSL helper.
   - *(Engineering call)* Using `kotlinx.serialization`'s `@SerialInfo` + `SerialDescriptor` keeps tool definitions concise, 100% multiplatform (Android, JVM, iOS, macOS, wasmJs), preserves identical JSON tool schemas sent to OpenAI, and eliminates both `kotlinx-schema-generator-json` and `kotlin-reflect` from tool registration. Add unit tests snapshotting every tool's generated `ToolDescriptor` before and after migration to guarantee byte-for-byte schema parity!
3. **Exclude Unused Transitives from `agents-core` (Android / JVM & Verify Native):**
   - Exclude from `agents-core` on Android (and common/JVM where link-safe):
     - `io.ktor:ktor-server-sse`, `io.ktor:ktor-server-cio`, `io.ktor:ktor-server-core`
     - `org.fusesource.jansi:jansi`
     - `moe.tlaster.koog:serialization-jackson`
     - `org.jetbrains.kotlinx:kotlinx-coroutines-jdk9`
     - `org.jetbrains.kotlinx:kotlinx-schema-generator-json`, `org.jetbrains.kotlinx:kotlinx-schema-generator-core`
     - `org.jetbrains.kotlin:kotlin-reflect` (verify no other dependency in `:app` requires `kotlin-reflect` at runtime!).
   - **Platform safety note for Kotlin/Native & wasmJs *(left to builder to verify during build)*:** Kotlin/Native KLIB linking fails if an upstream precompiled `.klib` (`agents-core-iosarm64.klib`) statically references symbols from an excluded KLIB. Therefore:
     - On **Android / JVM**: exclude cleanly and verify R8 + unit tests + runtime agent integration tests pass (confirming `kotlin.reflect`, `io.ktor.server`, `kotlinx.schema`, `jansi`, and `kotlin-reflect.pro` are gone from `app-release.apk`).
     - On **iOS / macOS / wasmJs**: test whether excluding `kotlinx-schema-generator-json` / `ktor-server-*` links cleanly; if `agents-core.klib` requires those KLIBs on the compile classpath, keep them on the Native classpath while ensuring our `FlareTool` migration makes `kotlinx.schema.json` and `ktor.server` unreachable so Kotlin/Native DCE strips them at link time! (If `agents-core` still retains `ktor-server` roots internally in Native, document exact remaining bytes for a follow-up in `moe.tlaster.koog`.)

---

### Workstream 4: Shared Network API & DTO Pruning (`misskey`, `xqt`, `bluesky`)

**Target savings:** **~0.6–1.1 MB raw DEX on Android** and **~2.5–5.0 MB `__text` (+ metadata) on iOS**.

**Measured Facts:**
- **Misskey (`1.78 MB` iOS `__text`, `335 KB` Android DEX):** Of 29 Ktorfit API interfaces (308 methods), **16 interfaces (146 methods) are completely unused**, and only **80 / 308 methods (26%)** are called anywhere! Because Ktorfit generates `_AccountApiImpl` etc. for every declared method (and `app.keep` keeps `de.jensklingenberg.ktorfit.**`), dead methods anchor hundreds of unused OpenAPI DTOs (including `AdminUpdateMetaRequest`, `ChartsInstance200Response`, and 20 KB `IUpdateRequest` whose `Lang` enum initializer alone is 50 KB on iOS).
- **XQT (`3.79 MB` iOS `__text`, `876 KB` Android DEX):** 112 API methods (39 unused across `CardsApi`, `DmApi`, `GuestApi`, `UsersApi`, `PostApi`, `TweetApi`, `V11PostApi`, etc.), 544 model files (54 already completely unreachable), **766 `@Serializable` classes** (`675 data class`es, `2,216` properties).
- **Bluesky (`2.96 MB` iOS `__text`, `896 KB` Android DEX):** Uses `SelectLexiconsTask` driven by `social/bluesky/api/lexicon-roots.txt` (79 roots).

**Design:**
1. **`social/misskey` Dead API & Model Pruning:**
   - Remove the 16 completely unused Ktorfit API interfaces (`AdminApi`, `AuthApi`, `ChartsApi`, `ClipApi`, `ClipsApi`, `DefaultApi`, `FederationApi`, `FlashApi`, `FlashsApi`, `GalleryApi`, `NonProductiveApi`, `NotificationsApi`, `PagesApi`, `ResetPasswordApi`, `RoleApi`, `WebhooksApi`) plus `AppApi` (0 used methods) and any DI bindings/factory references to them.
   - Prune unused methods from the remaining 12 used API interfaces (keeping only methods referenced by main or test code, verifying every call site across the entire repo including `:app`, `:desktopApp`, `:web-shared`, and tests).
   - Iteratively delete all now-unreferenced DTOs/enums under `social/misskey/.../api/model/`.
   - For remaining oversized request/response DTOs (e.g., `IUpdateRequest`, `User`, `MeDetailed`, `Meta200Response`), strip unused properties/enums (like `IUpdateRequest.Lang` if unused — or represent `lang` as `String?` instead of a 200-entry enum!) while preserving JSON wire compatibility (`ignoreUnknownKeys = true`).
2. **`social/xqt` Dead API, Model & `data class` Pruning:**
   - Remove completely unused Ktorfit API interfaces (`CardsApi`, `DmApi`, `GuestApi`, `UsersApi` — verifying against the entire repo first) and unused methods in `PostApi`, `TweetApi`, `V11PostApi`, `ListsApi`, `UserListApi`, `V20GetApi`, `OtherApi`.
   - Delete all unreachable model files under `social/xqt/.../model/` (the 54 already-unreachable files plus every model made unreachable by API pruning, such as `AudioSpaceByIDResponse`, `FleetlineResponse`, `UpdateAccountSettingsResponse`, unused `legacy/*` models).
   - **DTO Property & `data class` Slimming *(Engineering call)*:**
     - Audit the largest remaining `xqt/model` response DTOs (e.g., `UserLegacy`, `Tweet`, `Community`, `TimelineTwitterList`, `InboxUser`, `InboxTimelineEntry`, `TwitterArticle`): remove deserialized fields that are never read anywhere in the codebase (safe because Flare's JSON parser uses `ignoreUnknownKeys = true`; verify via unit tests and JSON fixture tests).
     - Convert pure wire-response DTOs in `xqt/model` and `misskey/api/model` that never rely on structural `equals`/`hashCode`/`copy`/destructuring from `data class` to regular `class` — eliminates compiler-generated `equals`, `hashCode`, `toString`, `copy`, and `component1..N` across hundreds of classes (especially impactful on Kotlin/Native iOS where unused data-class methods and metadata inflate `__text` and `__DATA_CONST`).
3. **`social/bluesky` Lexicon Audit:**
   - Audit `social/bluesky/api/lexicon-roots.txt` against actual usages in `social/bluesky` and remove any roots (and redundant `*.defs` roots that are only pulled transitively if unused) that are not actually called.
   - Check whether `generateUnknownsForSealedTypes` / `generateUnknownsForEnums` or unused `chat.bsky.convo` sub-records generate avoidable bloat without breaking unknown-variant forward compatibility (keep forward-compatibility safety; do **not** drop `Unknown` fallbacks if API deserialization could fail on new Bluesky server variants).
4. **Ktorfit Keep Rule Check (`app/src/main/keepRules/app.keep`):**
   - Audit whether `-keep class de.jensklingenberg.ktorfit.** { *; }` can be narrowed (e.g., to `TypeData` / converter types actually needed by Ktorfit 2.7.5) without breaking release runtime API calls; if Ktorfit 2.7.5 still needs the broader rule, keep it unchanged.

---

### Workstream 5: iOS `apple-shared` Export Narrowing & Kotlin/Native DCE

**Target savings:** **~8–15 MB raw iOS executable** (and substantially faster iOS/macOS release link times).

**Measured Facts:**
- `apple-shared/build.gradle.kts` exports **15 Gradle modules**, exposing **1,995 Swift types** in a `4.2 MB` `KotlinSharedUI.h` header, of which only **827 (41.5%)** are referenced in non-test Swift code.
- `_objc2kotlin_` + `_kotlin2objc_` thunks alone occupy **4.88 MB `__text`** (`feature.plugin` `1.50 MB`, `ui.presenter` `1.07 MB`, `ui.model` `0.82 MB`, `data.datasource` `0.30 MB`, `data.model` `0.21 MB`, `ui.route` `0.20 MB`), plus **~1.7 MB** ObjC metadata, **~0.6 MB** SKIE wrappers, and blocked Kotlin/Native DCE across all exported public symbols.
- `social/fanbox`, `social/pixiv`, `social/vvo` have **0** Swift references. `social/mastodon`, `social/nostr`, `social/xqt`, `social/bluesky`, `social/misskey` have only **1–7** Swift-referenced types each.

**Design:**
1. **Stop Exporting Zero-Reference Modules (`apple-shared/build.gradle.kts`):**
   - Change `projects.social.fanbox`, `projects.social.pixiv`, and `projects.social.vvo` from `api(...)` + `export(...)` to `implementation(...)` (still linked into `AppleKoinApplication` so Koin DI registers all their services/datasources identically, without exporting a single ObjC symbol).
   - Verify whether `appleApp` tests (`iosTests`, `iosControllerTests`, `macosTests`) reference any type from these 3 modules; if not, keep them internal.
2. **Narrow Exported Modules with Minimal Swift Touchpoints (`social/*`, `feature/tab`, `feature/login`, etc.):**
   - For modules where Swift only touches 1–7 types (`social/mastodon`, `social/nostr`, `social/xqt`, `social/bluesky`, `social/misskey`) AND for the huge `feature/plugin` (356 public types → 51 used in Swift) and `shared` (837 public types → 389 used in Swift):
     - **Primary mechanism *(Engineering call)*: `@HiddenFromObjC` on non-Swift-facing public declarations** (already opted in globally via `kotlin.experimental.ExperimentalObjCRefinement` in `FlareConventionSupport.kt`)!
       - Any `public` class, interface, object, or top-level function in `:shared`, `:feature:plugin`, `:feature:agent`, `:feature:subscription`, `:feature:login-api`, `:feature:login`, `:feature:tab`, and `:social:*` that is only `public` for cross-module Kotlin access (e.g., `data.datasource.*`, `data.repository.*`, `data.database.*`, `data.network.*`, `data.platform.*`, `feature.plugin.manifest.*`, `feature.plugin.runtime.*`, `feature.plugin.authoring.*`, `feature.plugin.adapter.*`, Koin modules, internal DTOs/mappers) gets `@HiddenFromObjC`.
       - Because `@HiddenFromObjC` leaves Kotlin `public` visibility untouched, **zero** Android, Desktop, Web, or cross-module Kotlin code breaks — while on Apple targets, Kotlin/Native skips generating ObjC interfaces, skips generating `_objc2kotlin_`/`_kotlin2objc_` bridges, skips generating SKIE Swift wrappers, and unlocks whole-program DCE for unused methods/classes!
     - **Where `export(...)` can also be dropped cleanly:** For `social/mastodon` (only `MastodonReportPresenter`), `social/nostr` (only `NostrRelaysPresenter`), `social/xqt` (only `XQTUiTimelineTabItemHelpers`), `social/bluesky` (3 types), and `social/misskey` (6 types), decide per module during implementation whether `@HiddenFromObjC` on the module's internal public types OR moving thin Swift-facing facade/interfaces to `:shared`/`:apple-shared` + removing `export(...)` is cleaner. *(Left to builder, with constraint: prefer `@HiddenFromObjC` when Swift directly instantiates/switches on concrete types to avoid unnecessary Swift churn; drop `export(...)` wherever zero Swift references remain.)*
3. **Audit SKIE Configuration (`apple-shared/build.gradle.kts`):**
   - Keep `enableFlowCombineConvertorPreview = true` (confirmed actively used by `KotlinPresenter.swift`, `WebViewProxy.swift`, and `RichTextUIView.swift` via `.toPublisher()`).
   - Keep `DefaultArgumentInterop.Enabled(false)` (already disabled).
   - For packages/types that remain exported only as opaque/backing types (not switched on or awaited in Swift), verify whether SKIE `SealedInterop` / `EnumInterop` / `SuspendInterop` / `FlowInterop` generate unused wrappers and disable them on non-UI packages via `skie { features { group("...") { ... } } }`.
4. **Automated Guardrail *(Engineering call)*:**
   - Verify with a quick script after changes that `KotlinSharedUI.h` exported `@interface`/`@protocol` count drops dramatically (target: from `~2,059` down toward `< 900`, matching actual Swift consumption) and that **both** `iOS` and `macOS` targets (plus `iOSTests`, `TimelineControllerTests`, `MacTimelineTests`) compile and pass with `koin-compiler-plugin 1.2.1`.

---

### Workstream 6: iOS Xcode Release Build Optimization, Firebase Core & Icon Assets

**Target savings:** **~4–7 MB iOS stripped executable + Assets.car** (~3–5 MB IPA download).

1. **Xcode Release Compiler & Asset Settings (`appleApp/project.yml`):**
   - Set Release-only build settings (keep Debug fast for dev iteration):
     - `SWIFT_OPTIMIZATION_LEVEL: -Osize` (currently `-O`; optimizes ~9 MB of Swift `__text` across `Flare`, `FlareAppleUI`, `FlareAppleCore`, and SPM packages).
     - `GCC_OPTIMIZATION_LEVEL: s` (for ObjC/C targets such as `CHTCollectionViewWaterfallLayoutObjC`, `nanopb`, etc.).
     - `ASSETCATALOG_COMPILER_OPTIMIZATION: space` (already verified via `actool`: cuts `Assets.car` from `8.66 MB` to `8.0 MB` with zero visual loss).
     - Deduplicate `OTHER_LDFLAGS`: currently expands to `-ObjC -ObjC` on iOS; clean up so `-ObjC` is declared cleanly once (or verify if `-ObjC` is still strictly required by `FirebaseAnalyticsCore` / `FirebaseCrashlytics` / `CHTCollectionViewWaterfallLayoutObjC`; keep single `-ObjC` if Firebase requires it, never break Crashlytics/Analytics swizzling).
   - **Evaluate during build *(left to builder to test & keep only if tests pass and size improves)*:**
     - `LLVM_LTO: YES_THIN` (on Release config for Swift/ObjC targets — measure size delta and build time impact; keep if net win and clean build).
     - `SWIFT_REFLECTION_METADATA_LEVEL: without-names` or `none` (currently `__swift5_typeref` + `__swift5_reflstr` + `__swift5_fieldmd` + `__swift5_capture` = `1.66 MB`! Must verify that SwiftUI, `Codable`, `Kingfisher`, `Textual`, `Drops`, `SwiftUIIntrospect`, and `Mirror` usages — if any — work with zero regressions across all iOS/macOS unit & UI tests before enabling).
   - Verify `STRIP_INSTALLED_PRODUCT = YES` and `STRIP_STYLE = all` remain active on Archive/Release and `DEBUG_INFORMATION_FORMAT = dwarf-with-dsym` stays intact for Crashlytics symbolication.
2. **Switch `FirebaseAnalytics` → `FirebaseAnalyticsCore` (`appleApp/project.yml`):**
   - Confirmed in `firebase-ios-sdk 13.3.0`'s `Package.swift`: `FirebaseAnalyticsCore` provides the exact `FirebaseAnalytics` module API (`import FirebaseAnalytics`, `Analytics.setAnalyticsCollectionEnabled(true)`) backed by `GoogleAppMeasurementCore`, **without** linking `GoogleAdsOnDeviceConversion.framework` (`5.0 MB` static archive), `GoogleAppMeasurementIdentitySupport`, or their `abseil` C++ (`264 KB __text`) dependencies!
   - Update `FirebaseOptionalApp` template in `appleApp/project.yml` from `product: FirebaseAnalytics` to `product: FirebaseAnalyticsCore` (applies cleanly to both `iOS` and `macOS` targets).
   - Verify `FirebaseBootstrap.swift` compiles and passes both iOS and macOS builds and tests.
3. **iOS Icon Assets Optimization (`appleApp/ios/Assets.xcassets`, `appleApp/ios/AppIcon.icon`):**
   - **Keep `AppIcon.icon` Liquid Glass intact** (per Approach 1 non-goal), while relying on `ASSETCATALOG_COMPILER_OPTIMIZATION = space` and auditing whether `icon.json` / SVG cleanup trims its compiled size without altering appearance.
   - **Keep `app_icon_preview_*` at `256×256` and normalize Display P3 → sRGB 8-bit *(User decision)*:** `app_icon_preview_*` is rendered at 96–120pt across `SplashScreen.storyboard`, `SplashScreen.swift`, `AboutScreen.swift`, and `AppIconSettingsScreen.swift`, so resolution must remain `256×256` to avoid soft rendering. Strip embedded Display P3 profiles from the 8 wide-gamut preview PNGs and convert to standard sRGB 8-bit PNG so `actool` drops redundant `ARGB-16` renditions (~450–500 KB saved in `Assets.car`, zero Swift/storyboard changes).
   - **Normalize `AppIcon_*.appiconset` Display P3 → sRGB 8-bit (`~2.0 MB`):** Currently each alternate icon (`256×256` RGBA PNG) compiles into BOTH `ARGB` and `ARGB-16` renditions for both `phone` and `pad` (`~280–325 KB` each). Convert/strip embedded Display P3 profiles to standard sRGB 8-bit PNG (where visually equivalent) so `actool` drops the redundant `ARGB-16` copies (~1.0 MB saved in `Assets.car`, for ~1.5 MB combined savings across preview + alternate icons).
   - Also audit `appleApp/ios/Assets.xcassets` + `FlareAppleResource.bundle` (`FontAwesome.xcassets` `893 KB`) for any unnecessary color profiles or unused assets.

---

## 6. Verification & Measurement Protocol

Every workstream must pass its functional tests **and** record before/after binary metrics using the exact same measurement methodology as the baseline:

### Size Measurement Commands
- **Android:**
  - `./gradlew :app:assembleRelease :app:bundleRelease`
  - Measure `app-release.apk` file size + `apkanalyzer apk download-size` + per-section (`*.dex`, `lib/`, `resources.arsc`, `assets/`, `org/`) + `apkanalyzer dex packages --proguard-mappings` + `apkanalyzer resources configs --type string`
  - Measure `app-release.aab` base split estimate (`arm64-v8a` + single locale)
- **iOS:**
  - `xcodegen generate --spec appleApp/project.yml`
  - `xcodebuild build -project Flare.xcodeproj -scheme iOS -configuration Release -destination "generic/platform=iOS" ... CODE_SIGNING_ALLOWED=NO`
  - Strip a copy of `Flare.app/Flare` with `strip -u -r` and measure: stripped executable raw & deflate size, `size -m` Mach-O segments (`__TEXT,__text`, `__DATA_CONST,__const`, `__swift5_*`), `Assets.car` size & `assetutil --info`, `*.lproj` total, and zipped `Flare.app` IPA estimate.

### Regression Test Gates
- **Kotlin / Android / Desktop / Web:**
  - `./gradlew :app:ktlintCheck :desktopApp:ktlintCheck`
  - `./gradlew allTests :desktopApp:test -x wasmJsBrowserTest` (or targeted module tests per workstream + full run at completion)
  - `./gradlew :app:assembleRelease :app:bundleRelease :app:check :app:lint -x ktlintCheck`
  - F-Droid FOSS simulation check (matching `.github/workflows/android.yml` `build-fdroid` sed strip + `:app:assembleRelease`)
- **Apple (iOS & macOS):**
  - `xcodegen generate --spec appleApp/project.yml`
  - iOS simulator build + `iOSTests` & `TimelineControllerTests`
  - macOS build + `MacTimelineTests` (verifying `apple-shared` + `FirebaseAnalyticsCore` + `project.yml` changes do not break macOS!)

---

## 7. Open Decisions Left to Builder

- Exact Gradle task implementation details for `compose-ui` string generation (keeping XMLs in `compose-ui/src/strings` vs `jvmMain/composeResources` vs disabling Android Compose resources plugin task, whichever integrates cleanest with AGP 9.5.3 + Compose Multiplatform 1.13.0).
- Whether `social/bluesky`, `social/mastodon`, `social/misskey`, `social/nostr`, and `social/xqt` keep `export(...)` with heavy `@HiddenFromObjC` vs relocating their 1–6 Swift-used presenters/types to drop `export(...)` entirely (choose whichever produces the largest size cut with minimal Swift churn).
- Whether `LLVM_LTO = YES_THIN` and `SWIFT_REFLECTION_METADATA_LEVEL = without-names` / `none` pass all iOS/macOS tests and produce meaningful size reductions; enable only those verified safe.
- Whether `agents-core-iosarm64.klib` allows direct dependency exclusion of `ktor-server-*` / `kotlinx-schema-generator-json` or relies on Kotlin/Native DCE after removing `SimpleTool` reflective calls.
