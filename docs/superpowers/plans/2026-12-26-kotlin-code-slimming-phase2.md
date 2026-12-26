# Flare Phase 2 Kotlin Code Slimming Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Further reduce iOS (`Flare.app` & IPA) and Android (APK & Play AAB) binary sizes on top of Phase 1 (`7fccf0f06`) by eliminating three high-impact Kotlin binary bloat sources: (1) uncompressed UTF-16 `BundledPluginSdk` string literals in `:feature:plugin`, (2) `quartz` `EventFactory`/`OptimizedJsonMapper` anchoring of unused NIPs in `:social:nostr`, and (3) Koog's heavyweight `prompt-executor-openai-client` DTO library in `:feature:agent`.

**Architecture:** Three independent, test-verified tasks executed in order of increasing scope (`feature/plugin` → `social/nostr` → `feature/agent`), followed by a final cross-platform verification and binary measurement task appending Phase 2 metrics to the existing design spec.

**Tech Stack:** Kotlin Multiplatform `2.4.21`, AGP `9.5.3`, Koin Compiler Plugin `1.2.1`, Koog `1.3.0`, Quartz `2.15.1`, Ktor `3.6.3`, Okio, `platform.zlib`, Xcode `27.3`.

**Spec:** [docs/superpowers/specs/2026-12-25-app-size-reduction-design.md](../specs/2026-12-25-app-size-reduction-design.md)

## Global Constraints

- All Kotlin modules enforce `allWarningsAsErrors = true` and `ktlintCheck` (`:app:ktlintCheck :desktopApp:ktlintCheck`).
- Preserve `// START Non-FOSS component` / `// END Non-FOSS component` blocks in `app/build.gradle.kts` and `apple-shared/build.gradle.kts`.
- Keep `koin-plugin = "1.2.1"` pinned in `gradle/libs.versions.toml`.
- Preserve Android, JVM (`:desktopApp`), iOS, macOS, and wasmJs compilation and test suites across all shared/feature/social edits.
- Never hand-roll Nostr secp256k1/Schnorr/NIP-04/NIP-44 cryptography — retain `quartz` `KeyPair`, `EventHasher`, `verify()`, `Nip19Parser`, `bechToBytes`, `toNsec`, `NostrSignerInternal` encryption/signing primitives.
- Keep `BundledPluginSdk` API (`paths: List<String>`, `read(path: String): String?`) and `DEFAULT_PLUGIN_ICON` 100% byte-for-byte compatible across Android, JVM, iOS, and macOS.
- Keep `AgentOpenAIClient` compatible with both OpenAI Chat Completions (`/chat/completions`) and OpenAI Responses API (`/responses`), including tool calling, image attachments (URL + inline base64), reasoning parts & `reasoning_effort`, custom headers, extra body properties, token usage metadata, endpoint auto-fallback, and redacted HTTP error messages.
- Run Gradle KMP target families **sequentially** with `--max-workers=2` (never invoke multiple KMP targets concurrently in one Gradle command, to avoid `:shared:ksp*` deadlocks).
- Pass `GRADLE_JVM_ARGS="-Xmx8G -Dfile.encoding=UTF-8"` (after `./gradlew --stop`) for `:apple-shared:linkReleaseFrameworkIosArm64` and `xcodebuild` Release builds.

---

### Task 1: Compress `BundledPluginSdk` Payload On Demand (`:feature:plugin`)

**Files:**
- Modify: `feature/plugin/build.gradle.kts`
- Create: `feature/plugin/src/commonMain/kotlin/dev/dimension/flare/feature/plugin/authoring/BundledPluginSdkArchive.kt`
- Create: `feature/plugin/src/androidJvmMain/kotlin/dev/dimension/flare/feature/plugin/authoring/BundledPluginSdkStorage.androidJvm.kt`
- Create: `feature/plugin/src/appleMain/kotlin/dev/dimension/flare/feature/plugin/authoring/BundledPluginSdkStorage.apple.kt`
- Create: `feature/plugin/src/commonTest/kotlin/dev/dimension/flare/feature/plugin/authoring/BundledPluginSdkCommonTest.kt`

**Interfaces:**
- Consumes: 27 SDK documentation files under `feature/plugin/sdk/skill/flare-plugin/` + `feature/plugin/agent/README.md` + `assets/github-template/assets/icon.png` (transformed identically to current `generatePluginSdk` task).
- Produces: Identical `internal object BundledPluginSdk` (`val paths: List<String>`, `fun read(path: String): String?`) and `internal const val DEFAULT_PLUGIN_ICON: String`, backed by a single raw-deflate level-9 compressed binary archive (~80 KiB) instead of `393 KiB` of UTF-8 (`~780 KiB` UTF-16 on iOS) Kotlin string literals.

- [ ] **Step 1: Design deterministic binary archive format + Gradle generation in `feature/plugin/build.gradle.kts`**

Update `generatePluginSdk` in `feature/plugin/build.gradle.kts`:
1. Keep the exact same 27 document transformations and `DEFAULT_PLUGIN_ICON` Base64 string (byte-for-byte identical document content).
2. Pack all 27 `(path, text)` entries into a simple deterministic binary payload:
   - `4-byte big-endian int`: entry count
   - For each entry (preserving exact insertion order so `BundledPluginSdk.paths` order is unchanged):
     - `4-byte big-endian int`: UTF-8 path byte length + UTF-8 path bytes
     - `4-byte big-endian int`: UTF-8 content byte length + UTF-8 content bytes
3. Compress the binary payload using `java.util.zip.Deflater(Deflater.BEST_COMPRESSION, /* nowrap = */ true)` (raw deflate stream, no zlib/gzip wrapper). Record exact `uncompressedSize` (`Int`).
4. Emit two generated outputs (wired to the respective source sets):
   - **For `androidJvmMain` resources** (`layout.buildDirectory.dir("generated/pluginSdkResources")`): write the raw deflated bytes to `dev/dimension/flare/feature/plugin/authoring/bundled-plugin-sdk.deflate` (0 bytes in Android DEX! Loaded via classloader `getResourceAsStream` on Android, Desktop JVM, and `jvmTest`). Also generate tiny `BundledPluginSdkMeta.kt` in `commonMain` holding only `DEFAULT_PLUGIN_ICON`, `BUNDLED_PLUGIN_SDK_PATHS`, and `BUNDLED_PLUGIN_SDK_UNCOMPRESSED_SIZE` (`~2 KiB` total!).
   - **For `appleMain` Kotlin source** (`layout.buildDirectory.dir("generated/pluginSdkApple")`): pack the raw deflated bytes into a 15-bit-per-`Char` BMP string literal using code points `0x0100..0x80FF` (completely avoiding ASCII escapes and UTF-16 surrogates `0xD800..0xDFFF`, chunked at 8,000 chars into `arrayOf(...)`), plus the exact compressed byte length (`BUNDLED_PLUGIN_SDK_COMPRESSED_SIZE`). That stores `~80 KiB` compressed bytes in `~88 KiB` of `__DATA_CONST,__const` on iOS/macOS (down from `~780 KiB`!) with zero Xcode bundle changes and full compatibility with standalone `test.kexe` tests!
   - Ensure `androidJvmMain.resources.srcDir(...)` and `appleMain.kotlin.srcDir(...)` and `commonMain.kotlin.srcDir(...)` have clean Gradle task dependencies (never breaking configuration cache or incremental builds).

- [ ] **Step 2: Implement cross-platform on-demand decoder & platform storage**

1. Create `BundledPluginSdkArchive.kt` in `commonMain`:
   - `internal expect fun loadBundledPluginSdkBytes(): ByteArray`
   - `internal expect fun inflateRawDeflate(compressed: ByteArray, expectedSize: Int): ByteArray`
   - `internal object BundledPluginSdk`:
     - `val paths: List<String>` (from `BUNDLED_PLUGIN_SDK_PATHS`, zero decompression just to list paths!)
     - Lazy in-memory `Map<String, String>` populated on first `read(path)` call by inflating `loadBundledPluginSdkBytes()` and parsing the length-prefixed binary entries.
     - `fun read(path: String): String?` returns `documents[path]`.
2. Create `BundledPluginSdkStorage.androidJvm.kt` in `androidJvmMain`:
   - `loadBundledPluginSdkBytes()` reads `/dev/dimension/flare/feature/plugin/authoring/bundled-plugin-sdk.deflate` via `BundledPluginSdk::class.java.getResourceAsStream(...)` (failing clearly if missing).
   - `inflateRawDeflate(...)` uses `java.util.zip.Inflater(true)` with strict `expectedSize` bounds check and `try/finally { inflater.end() }`.
3. Create `BundledPluginSdkStorage.apple.kt` in `appleMain`:
   - `loadBundledPluginSdkBytes()` unpacks the 15-bit BMP chunks (`code - 0x0100`) back to exact `BUNDLED_PLUGIN_SDK_COMPRESSED_SIZE` bytes.
   - `inflateRawDeflate(...)` uses `platform.zlib.inflateInit2(stream.ptr, -MAX_WBITS)` (matching `shared/src/appleMain/.../CacheBlobCompression.apple.kt` with strict `expectedSize` check and `try/finally { inflateEnd(stream.ptr) }`).

- [ ] **Step 3: Add cross-platform unit test & verify Android, JVM, iOS, and macOS**

1. Add `BundledPluginSdkCommonTest.kt` in `feature/plugin/src/commonTest/` verifying:
   - `BundledPluginSdk.paths` has 27 unique non-empty paths including `"README.md"`, `"ABI.md"`, `"assets/github-template/manifest.json"`, `"assets/github-template/plugin.js"`.
   - Every path in `BundledPluginSdk.paths` returns non-blank content via `BundledPluginSdk.read(path)`.
   - Unknown paths return `null`.
   - `DEFAULT_PLUGIN_ICON` is non-blank.
2. Run verification sequentially with `--max-workers=2`:
   - `./gradlew :feature:plugin:jvmTest --max-workers=2 --stacktrace` (verifies `BundledPluginSdkTest` exact byte-for-byte parity against original SDK files + `PluginAuthoringServiceV1Test` + new `BundledPluginSdkCommonTest`!)
   - `./gradlew :feature:plugin:macosArm64Test --max-workers=2 --stacktrace` (verifies Apple 15-bit BMP unpacking + `platform.zlib` raw deflate decoding on real Native runtime!)
   - `./gradlew :feature:plugin:compileKotlinIosArm64 --max-workers=2 --stacktrace`
   - `./gradlew :app:assembleRelease --max-workers=2 --stacktrace` and verify `dev/dimension/flare/feature/plugin/authoring/bundled-plugin-sdk.deflate` is present in `app-release.apk` and `BundledPluginSdk` DEX size dropped substantially!
   - `./gradlew :app:ktlintCheck :desktopApp:ktlintCheck --max-workers=2 --stacktrace` + check ktlint on edited `:feature:plugin` files.

- [ ] **Step 4: Commit**

```bash
git add feature/plugin
git commit -m "perf(plugin): store BundledPluginSdk as compressed on-demand archive"
```

---

### Task 2: Detach `:social:nostr` from `quartz` `EventFactory` / `OptimizedJsonMapper` / `NostrClient`

**Files:**
- Create: `social/nostr/src/commonMain/kotlin/dev/dimension/flare/data/network/nostr/NostrWireCodec.kt`
- Create: `social/nostr/src/commonMain/kotlin/dev/dimension/flare/data/network/nostr/FlareNostrClient.kt`
- Modify: `social/nostr/src/commonMain/kotlin/dev/dimension/flare/data/network/nostr/NostrRelayClient.kt`
- Modify: `social/nostr/src/commonMain/kotlin/dev/dimension/flare/data/network/nostr/NostrSigning.kt`
- Modify: `social/nostr/src/commonMain/kotlin/dev/dimension/flare/data/network/nostr/NostrCompat.kt`
- Modify: `social/nostr/src/commonMain/kotlin/dev/dimension/flare/data/network/nostr/NostrPublicEventCache.kt`
- Modify: `social/nostr/src/commonMain/kotlin/dev/dimension/flare/data/network/nostr/NostrService.kt`
- Modify: `social/nostr/src/commonTest/kotlin/dev/dimension/flare/data/network/nostr/QuartzTestRelays.kt`
- Modify: `social/nostr/src/commonTest/kotlin/dev/dimension/flare/data/network/nostr/NostrRelayCompatibilityTest.kt`
- Modify: any other tests in `social/nostr/src/commonTest/` that construct `NostrClient` or `QuartzEvent.fromJson` (keep all behavioral assertions intact!)

**Interfaces:**
- Consumes: `quartz` crypto & bech32 primitives ONLY — `KeyPair`, `EventHasher`, `verify()`, `Nip19Parser`, `bechToBytes`, `toNsec`, `hexToByteArray`, `toHexKey`, `NormalizedRelayUrl`, `RelayUrlNormalizer`, `NostrSignerInternal` (verify its `nip04`/`nip44` encrypt/decrypt & sign do NOT touch `EventFactory`/`EventAssembler`!), `QuartzEvent` constructor (`Event(id, pubKey, createdAt, kind, tags, content, sig)`), `EventTemplate`, `QuartzFilter` (or Flare's own `Filter`).
- Produces: Lightweight Ktor WebSocket `FlareNostrClient` (NIP-01 `REQ`/`CLOSE`/`EVENT`/`EOSE`/`CLOSED`/`OK`/`NOTICE` + NIP-42 `AUTH`), `kotlinx.serialization.json`-based event/filter/message codec (`NostrWireCodec`), and lightweight NIP-46 bunker JSON-RPC client — with **ZERO** references to `EventFactory`, `EventAssembler`, `OptimizedJsonMapper`, `KiteReader`, `EventKSerializer`, `NostrClient`, `MessageDecoder`, `RemoteSignerManager`, `NostrSignerRemote`, `NostrConnectEvent`, `QuartzGenericRepostEvent`, or `QuartzReactionEvent`.

- [ ] **Step 1: Verify exact `quartz` crypto entry points free of `EventFactory`**

Before editing, inspect `quartz-jvm.jar` via `javap` / Python on:
- `com.vitorpamplona.quartz.nip01Core.crypto.Nip01Crypto` (or `NostrSignerInternal.sign` / `encrypt` / `decrypt`)
- `com.vitorpamplona.quartz.nip44Encryption.Nip44` and `com.vitorpamplona.quartz.nip04Dm.crypto.Nip04`
- `com.vitorpamplona.quartz.nip46RemoteSigner.NostrConnectURI`
- `com.vitorpamplona.quartz.nip01Core.relay.normalizer.RelayUrlNormalizer`
Confirm none of the retained `quartz` methods transitively reference `EventFactory`, `EventAssembler`, `OptimizedJsonMapper`, `KiteReader`, or `EventKSerializer`. (If `NostrSignerInternal.sign` calls `EventAssembler` -> `EventFactory`, sign events directly using `EventHasher.hashId(...)` + `Nip01Crypto.sign(idBytes, privKey)` -> `QuartzEvent(id, pubKey, createdAt, kind, tags, content, sig)`! If `NostrConnectURI` pulls `OptimizedJsonMapper`, parse/build `bunker://` and `nostrconnect://` URIs cleanly with Ktor `Url`!)

- [ ] **Step 2: Implement `NostrWireCodec.kt` (JSON wire encoding/decoding without `OptimizedJsonMapper`)**

Create `NostrWireCodec.kt` using `dev.dimension.flare.common.JSON` (`kotlinx.serialization.json`):
1. `parseNostrEventJson(raw: String): QuartzEvent` and `parseNostrEventElement(obj: JsonObject): QuartzEvent` (strictly validating required NIP-01 fields `id`, `pubkey`, `created_at`, `kind`, `tags`, `content`, `sig` and constructing `QuartzEvent(...)` directly).
2. `QuartzEvent.toWireJson(): String` and `QuartzEvent.toWireJsonObject(): JsonObject`.
3. `EventTemplate<*>.toUnsignedWireJson(pubkeyHex: String): String` (computing `id` via `EventHasher.hashId(pubkeyHex, createdAt, kind, tags, content)`).
4. `Filter.toWireJsonObject(): JsonObject` (handling `ids`, `authors`, `kinds`, `tags`, `since`, `until`, `limit`, `search`) and `Filter.matches(event: QuartzEvent): Boolean`.
5. Client-to-relay and relay-to-client NIP-01/NIP-42 frame serializers/parsers:
   - Outgoing: `encodeReqMessage(subId, filters)`, `encodeCloseMessage(subId)`, `encodeEventMessage(event)`, `encodeAuthMessage(event)`
   - Incoming sealed interface `RelayMessage`: `EventMessage(subId, event)`, `EoseMessage(subId)`, `ClosedMessage(subId, message)`, `OkMessage(eventId, accepted, message)`, `AuthMessage(challenge)`, `NoticeMessage(message)`
6. Machine-readable prefix parser (`auth-required:`, `restricted:`, `duplicate:`, `pow:`, `blocked:`, `rate-limited:`, `invalid:`, `error:`) matching NIP-01/NIP-42 behavior.

- [ ] **Step 3: Implement `FlareNostrClient.kt` & update `NostrRelayClient.kt`**

Replace `quartz`'s `INostrClient` / `NostrClient` / `RelayAuthenticator` with Flare's own `FlareNostrClient` (interface + Ktor WebSocket implementation, accepting an injectable WebSocket transport factory so `QuartzTestRelays.kt` and `NostrRelayCompatibilityTest.kt` test against in-memory fake relays deterministically without real network I/O!):
1. Per-relay connection pool with lazy connect, automatic reconnect on next request/publish if closed, thread-safe subscription registry (`subId -> (relays, filters, listener)`), and clean `close()`.
2. NIP-42 `AUTH` handling:
   - Track latest `AUTH` challenge & auth success counter (`authSuccessMarks` / `awaitAuthOutcome`) per relay.
   - When a relay sends `["AUTH", challenge]`, invoke the configured auth callback (`(relay, challenge, interactive) -> QuartzEvent?`) which signs a kind `22242` event (`tags = [["relay", relay.url], ["challenge", challenge]]`) and sends `["AUTH", signedEvent]`, tracking `["OK", authEventId, true/false, msg]`.
   - When `fetch` receives `CLOSED` with `auth-required:` or `publish` receives `OK` false with `auth-required:`, wait for relay auth completion and re-issue the `REQ` or `EVENT` (idempotent with same signed event ID), preserving the exact behavior tested by `NostrRelayCompatibilityTest`!
3. Preserve exact `fetchNostrEventsResult(...)` semantics:
   - Deduplicate by `event.id`, match filters, verify `event.verify()`
   - `settleAfterFirstEvent` fast-settle window (2s) for non-replaceable filters vs full `EOSE`/idle-timeout collection for replaceable lists (`0`, `3`, `10000..19999`, `30000..39999`)
   - Accurate `anyRelayServed` and diagnostic `detail` (`doneReasons` / `stalled` / timeout)
4. Preserve exact `publishNostrEvent(...)` semantics:
   - Require `relays.isNotEmpty()` and `event.verify()`
   - Track `authSuccessMarks`, publish to all relays, await `OK` per relay, retry `auth-required:` relays after `awaitAuthOutcome`, require `accepted >= minOf(3, relays.size)`!

- [ ] **Step 4: Replace `NostrSignerRemote` / `RemoteSignerManager` / `QuartzEvent.fromJson` / `QuartzGenericRepostEvent` / `QuartzReactionEvent`**

1. In `NostrSigning.kt`:
   - Local signing: sign directly via `EventHasher.hashId(...)` + `Nip01Crypto.sign(...)` (or verified `EventFactory`-free `quartz` signer) -> `QuartzEvent(...)` (never calling `EventAssembler`).
   - NIP-46 Bunker (`NostrBunkerSession` & `NostrQrLogin`): replace `NostrSignerRemote`, `RemoteSignerManager`, `NostrConnectEvent`, `BunkerRequest`, `SignResponse` with clean NIP-46 JSON-RPC over `FlareNostrClient` using kind `24133` events encrypted/decrypted with `NostrSignerInternal` NIP-44 (with NIP-04 fallback when bunker payload contains `?iv=`, preserving exact NIP-46 compatibility!). Parse/build `bunker://` and `nostrconnect://` URIs cleanly.
   - Amber signing: parse returned JSON via `parseNostrEventJson(...)` and build unsigned JSON via `toUnsignedWireJson(pubkeyHex)`.
2. In `NostrCompat.kt`, `NostrPublicEventCache.kt`, and `NostrService.kt`:
   - Replace `QuartzEvent.fromJson(...)` with `parseNostrEventJson(...)` and `event.toJson()` with `event.toWireJson()`.
   - Replace `QuartzGenericRepostEvent.build(...)` (kind `16` with `["e", target.id]`, `["p", target.pubKey]`, `["k", target.kind.toString()]`, content = `target.toWireJson()`) and `QuartzReactionEvent.like(...)` (kind `7` with content `"+"`, `["e", target.id]`, `["p", target.pubKey]`, `["k", target.kind.toString()]`) directly via `eventTemplate(...)` — verifying exact tag parity with existing tests!

- [ ] **Step 5: Update test relay harness and verify ALL tests + DCE elimination of `EventFactory`**

1. Update `QuartzTestRelays.kt` and `NostrRelayCompatibilityTest.kt` (and any other `social/nostr` tests referencing `NostrClient` / `INostrClient`) to wire into `FlareNostrClient`'s fake WebSocket transport while keeping EVERY behavioral test assertion intact!
2. Run verification sequentially with `--max-workers=2`:
   - `./gradlew :social:nostr:jvmTest --max-workers=2 --stacktrace` (all 124+ tests must pass!)
   - `./gradlew :social:nostr:iosSimulatorArm64Test --max-workers=2 --stacktrace` (all 121+ tests must pass!)
   - `./gradlew :social:nostr:compileKotlinIosArm64 :app:compileReleaseKotlin :desktopApp:compileKotlin --max-workers=2 --stacktrace`
   - Link Release iOS framework (`./gradlew --stop && ./gradlew :apple-shared:linkReleaseFrameworkIosArm64 --no-daemon --stacktrace --max-workers=2 "-Dorg.gradle.jvmargs=-Xmx8G -Dfile.encoding=UTF-8"`) and verify via `nm` on `KotlinSharedUI.framework/KotlinSharedUI` that `EventFactory`, `nip64Chess`, `nip34Git`, `nip15Marketplace`, `openagents`, `buzz`, `nip47WalletConnect` are **`0` symbols / `0` bytes** and measure exact `KotlinSharedUI` static archive delta!
   - Run `:app:ktlintCheck :desktopApp:ktlintCheck` and check ktlint on all edited `:social:nostr` files (0 violations in edited files).

- [ ] **Step 6: Commit**

```bash
git add social/nostr
git commit -m "perf(nostr): replace quartz NostrClient/EventFactory with lightweight Ktor WebSocket client"
```

---

### Task 3: Replace `koog.prompt.executor.openai.client` with Lightweight Flare `OpenAILLMClient` (`:feature:agent`)

**Files:**
- Modify: `gradle/libs.versions.toml`
- Modify: `feature/agent/build.gradle.kts`
- Create: `feature/agent/src/commonMain/kotlin/dev/dimension/flare/feature/agent/runtime/FlareOpenAIClient.kt` (or refactor directly inside `AgentOpenAIClient.kt`)
- Modify: `feature/agent/src/commonMain/kotlin/dev/dimension/flare/feature/agent/runtime/AgentOpenAIClient.kt`
- Modify: `feature/agent/src/commonMain/kotlin/dev/dimension/flare/feature/agent/runtime/AiConfigKoogBridge.kt`
- Create: `feature/agent/src/commonTest/kotlin/dev/dimension/flare/feature/agent/runtime/AgentOpenAIClientProtocolTest.kt`

**Interfaces:**
- Consumes: `ai.koog.prompt.executor.clients.LLMClient` (from `moe.tlaster.koog:prompt-executor-clients:1.3.0`), `ai.koog.prompt.executor.llms.MultiLLMPromptExecutor` (from `prompt-executor-model`), `ai.koog.http.client.KoogHttpClient` (from `http-client-ktor`), `ai.koog.prompt.Prompt`, `ai.koog.prompt.message.Message`, `ai.koog.agents.core.tools.ToolDescriptor`.
- Produces: Lightweight `AgentOpenAIClient : LLMClient()` implementing Chat Completions (`/chat/completions`) and Responses API (`/responses`) over `KoogHttpClient` using `kotlinx.serialization.json` (`JsonObject`/`JsonArray`), eliminating `prompt-executor-openai-client` (`~1.15 MiB` on iOS, `~250–350 KiB` on Android) with zero behavioral regressions.

- [ ] **Step 1: Inspect existing Koog `OpenAILLMClient` wire conventions & `:feature:agent` tests**

1. Read `feature/agent/src/commonTest/kotlin/dev/dimension/flare/feature/agent/runtime/AgentAiConfigurationTest.kt`, `AgentImageFallbackTest.kt`, `AgentIntermediateMessagesTest.kt`, `AgentIterationLimitTest.kt`, and `feature/agent/src/jvmTest/kotlin/dev/dimension/flare/feature/agent/common/AgentChatHistoryProviderTest.kt` + `AgentLocalIntegrationTest.kt` to capture EVERY exact OpenAI Chat Completions and Responses API request/response JSON shape, header, metadata key, reasoning representation, tool schema, and error path exercised by Flare!
2. Inspect `OpenAIModels` context lengths in cached `prompt-executor-openai-client-jvm-1.3.0.jar` (`javap` / Kotlin inspect) so our compact model-context-length map in `AiConfigKoogBridge.kt` preserves identical context lengths for known OpenAI models.
3. Inspect `LLMClient` abstract/open methods in `prompt-executor-clients-jvm-1.3.0.jar` and confirm `KoogHttpClient` request/post methods (`post(path, request, requestType, responseType)` or raw `String` / `JsonElement` POST) so our implementation integrates cleanly with `KoogHttpClient.Factory` (including all existing Ktor `MockEngine` tests!).

- [ ] **Step 2: Swap Gradle dependency (`prompt-executor-openai-client` → `prompt-executor-clients`)**

1. In `gradle/libs.versions.toml`: replace `koog-prompt-executor-openai-client` with `koog-prompt-executor-clients = { module = "moe.tlaster.koog:prompt-executor-clients", version.ref = "koog" }`.
2. In `feature/agent/build.gradle.kts`: swap `libs.koog.prompt.executor.openai.client` → `libs.koog.prompt.executor.clients` (keeping existing `koogExclusions`).

- [ ] **Step 3: Implement lightweight `AgentOpenAIClient` extending `LLMClient` directly**

Implement clean, minimal, well-structured Chat Completions and Responses API wire serialization/deserialization using `kotlinx.serialization.json` (`JsonObject`/`JsonArray`/`JsonPrimitive`, avoiding dozens of heavyweight `@Serializable` OpenAI DTOs!):
1. **Common transport:**
   - Extend `LLMClient()` with `override fun llmProvider(): LLMProvider = LLMProvider.OpenAI` and `override fun close()`.
   - Build `KoogHttpClient` via the injected `KoogHttpClient.Factory` passing `openAIRequestHeaders(apiKey, customHeaders)`, `baseUrl`, timeouts, and `Json`.
   - Preserve exact endpoint selection, pinning (`pinnedEndpoint`), `confirmedEndpoint` callback, `rejectsEndpoint` auto-fallback (`Completions` ↔ `Responses`), `scopedPrompt` reasoning filtering across scope boundaries, `scopeKey` metadata tagging, and `withoutEchoedHeaders` redaction!
   - Implement `moderate(...)` throwing `UnsupportedOperationException("Moderation is not supported by Flare's OpenAI agent client")`.
2. **Chat Completions (`/chat/completions`):**
   - Request JSON: `model`, `messages` (`system`, `user` with text + image_url `{url: urlOrDataUri}` parts, `assistant` with `content` + `tool_calls`, `tool` with `tool_call_id` + `name` + `content` — note image attachments in tool results if any!), `tools` (`type: "function"`, `function: {name, description, parameters}` built from `ToolDescriptor`), `tool_choice` (`auto`/`none`/`required`/named function), `temperature`, `max_tokens`/`max_completion_tokens`, plus `additionalProperties` merged cleanly (preserving `reasoning_effort` and `extraBody` fields).
   - Response JSON parsing: `choices[0].message` → `content` (`MessagePart.Text`), `reasoning_content` / `reasoning` (`MessagePart.Reasoning` if present), `tool_calls` (`MessagePart.Tool.Call(id, tool, content)`), `usage` (`prompt_tokens`, `completion_tokens`, `total_tokens` → `ResponseMetaInfo`), preserving `rawResponse` / `finishReason` / metadata as expected by Koog & tests!
3. **Responses API (`/responses`):**
   - Request JSON: `model`, `input` items (`system`/`developer` message, `user` message with `input_text` + `input_image`, `assistant` message with `output_text` + `reasoning` items carrying `id`/`encrypted_content`/`summary` when in-scope + `function_call` items, `function_call_output` items for `MessagePart.Tool.Result`), `tools` (`type: "function"`, `name`, `description`, `parameters`), `tool_choice`, `store: false`, `max_output_tokens`, `temperature` (only when reasoning disabled), `reasoning`, plus filtered `additionalProperties` matching existing `forResponses()` rules!
   - Response JSON parsing: `output` array (`reasoning` → `MessagePart.Reasoning` preserving `id`, `encrypted_content`, `summary`; `message` → `output_text` / `refusal` → `MessagePart.Text`; `function_call` → `MessagePart.Tool.Call(call_id, name, arguments)`), `usage` (`input_tokens`, `output_tokens`, `total_tokens` → `ResponseMetaInfo`), and top-level `error` handling!
4. **Tool parameter JSON schema helper:**
   - Convert `ToolDescriptor` (`requiredParameters` + `optionalParameters` with `ToolParameterType.{String,Integer,Float,Boolean,Null,Enum,List,Object,AnyOf}`) to valid OpenAI JSON Schema `JsonObject` (`type: "object"`, `properties`, `required`, `additionalProperties: false` where appropriate).

- [ ] **Step 4: Write targeted protocol unit tests & verify all targets**

1. Create `AgentOpenAIClientProtocolTest.kt` in `feature/agent/src/commonTest/` covering:
   - Chat Completions: system/user/image URL/inline base64 image/tool call/tool result/tool schema serialization, `reasoning_content` & usage parsing, extra body merging.
   - Responses API: `input` items, `function_call` / `function_call_output`, `reasoning` round-trip (`id` + `encrypted_content` + `summary`) within same scope vs stripped across scope change, `store: false`, `reasoning_effort` → `reasoning.effort`, sampling-field stripping, usage parsing.
   - Endpoint auto-fallback (`404`/`405`/unsupported endpoint) and header redaction in errors.
2. Run verification sequentially with `--max-workers=2`:
   - `./gradlew :feature:agent:jvmTest --max-workers=2 --stacktrace` (all 174+ existing + new tests must pass!)
   - `./gradlew :feature:agent:iosSimulatorArm64Test --max-workers=2 --stacktrace` (all 147+ existing + new tests must pass!)
   - `./gradlew :feature:agent:macosArm64Test --max-workers=2 --stacktrace`
   - `./gradlew :feature:agent:compileKotlinWasmJs :app:compileReleaseKotlin :desktopApp:compileKotlin --max-workers=2 --stacktrace` (run sequentially!)
   - `./gradlew :app:ktlintCheck :desktopApp:ktlintCheck --max-workers=2 --stacktrace` + ktlint check on all edited `:feature:agent` files.

- [ ] **Step 5: Commit**

```bash
git add gradle/libs.versions.toml feature/agent
git commit -m "perf(agent): replace koog OpenAI client dependency with lightweight Flare OpenAI client"
```

---

### Task 4: Phase 2 Cross-Platform Regression Verification & Final Size Measurement

**Files:**
- Modify: `docs/superpowers/specs/2026-12-25-app-size-reduction-design.md` (append Phase 2 measured results and also fix the minor Task 5 row counts `304`/`35`/`17,625,747 B` noted in Phase 1 final review)

**Interfaces:**
- Consumes: Completed Phase 2 Tasks 1–3.
- Produces: Verified cross-platform builds/tests, confirmed `0` bytes for `quartz` `EventFactory`/dead NIPs and `ai.koog.prompt.executor.clients.openai.*`, and exact Phase 1 → Phase 2 → Cumulative Android & iOS before/after size report.

- [ ] **Step 1: Run cross-platform verification gates (sequential, `--max-workers=2`)**

1. `./gradlew :app:ktlintCheck :desktopApp:ktlintCheck --max-workers=2 --stacktrace`
2. `./gradlew :feature:plugin:jvmTest :social:nostr:jvmTest :feature:agent:jvmTest :desktopApp:test --max-workers=2 --stacktrace`
3. `./gradlew :social:nostr:iosSimulatorArm64Test :feature:agent:iosSimulatorArm64Test --max-workers=2 --stacktrace` + `:feature:plugin:macosArm64Test :social:nostr:macosArm64Test :feature:agent:macosArm64Test --max-workers=2 --stacktrace` + `:shared:compileKotlinWasmJs :feature:agent:compileKotlinWasmJs --max-workers=2 --stacktrace`
4. `./gradlew :app:assembleRelease :app:bundleRelease :app:check :app:lint -x ktlintCheck --max-workers=2 --stacktrace`
5. `bash .github/scripts/check_fdroid_nonfoss_pr.sh`

- [ ] **Step 2: Rebuild iOS & macOS Release and run Apple test suites**

1. `xcodegen generate --spec appleApp/project.yml`
2. `./gradlew --stop` and rebuild iOS Release (`generic/platform=iOS`) and macOS Release (`platform=macOS,arch=arm64`) with `GRADLE_JVM_ARGS="-Xmx8G -Dfile.encoding=UTF-8"` and `CODE_SIGNING_ALLOWED=NO`.
3. Run `iOSTests` (on an isolated temporary `iPhone 17 Pro` iOS 27.2 simulator, deleted on exit), `AppleKoinResolutionTests`, and `MacTimelineTests`.

- [ ] **Step 3: Measure final Android & iOS sizes and verify symbol elimination**

Measure using exact same baseline methodology:
- Android: `app-release.apk` file-size, `apkanalyzer apk download-size`, `*.dex` raw/compressed, DEX defined bytes/methods/classes, `app-release.aab` size & Play single-device estimate, `ai.koog` & `dev.dimension.flare.feature.plugin` & `com.vitorpamplona.quartz` DEX sizes, confirm `bundled-plugin-sdk.deflate` present in APK.
- iOS: stripped `Flare` raw/deflate, Mach-O `__TEXT,__text` & `__DATA_CONST,__const`, `KotlinSharedUI` static archive & `KotlinSharedUI.h` count, installed `Flare.app`, zipped IPA estimate, and `nm` verification of `com.vitorpamplona.quartz` (confirm `EventFactory`, `nip64Chess`, `openagents`, `buzz`, `nip34Git`, `nip15Marketplace` = `0 B`), `ai.koog.prompt.executor.clients.openai` = `0 B`, and `BundledPluginSdk` `__DATA_CONST` reduction.
- Update `docs/superpowers/specs/2026-12-25-app-size-reduction-design.md` with Section 8.6 ("Phase 2 Kotlin Code Slimming Results") + cumulative baseline → Phase 1 → Phase 2 comparison table (and reconcile the 3 minor Phase 1 Task 5 table figures).

- [ ] **Step 4: Commit**

```bash
git add docs/superpowers/specs/2026-12-25-app-size-reduction-design.md
git commit -m "docs(spec): record Phase 2 Kotlin slimming verified size reductions"
```
