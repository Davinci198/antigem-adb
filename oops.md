# OOM Crash Analysis & Fix Plan (`2.0.8 (161)`)

Investigation notes from three release OOM crash reports on **AntiGem `2.0.8 (161)`** (`ai.antigem` release, `isChrootEnabled: false`, `Open chat agent: AGY`), which **already includes** the prior chat memory fixes (`23776a9d` `InlineMediaStore`/caches and `8fe846fc` windowed chat loading + `toolPreviews`).

> **Key Android heap context:** All three crashes are on Android 9–16 (API 28–36), where `Bitmap` pixel buffers live in **native** memory. `Memory: used X MB of max 512 MB` in `CrashHandler.kt` (`Runtime.getRuntime().totalMemory() - freeMemory()`) and ART's `growth limit 536870912` measure **pure Java/Kotlin heap** (`ByteArray`, `ByteString`, `String`, Protobuf `Step`, `ByteArrayOutputStream`, `ChatMessage`, etc.).

---

## The Three Crash Reports

### Crash 1 — Heap 99% Full (`507 / 512 MB`), 112-Byte Allocation Victim
- **Device / OS:** motorola moto g96 5G, Android 16 (API 36), `arm64-v8a`
- **Thread:** `main` · **Uptime:** `91 h 15 min` · **On screen:** `yes` · **Open chat agent:** `AGY`
- **Memory:** `used 507 MB of max 512 MB` (phone: `1586 MB free of 7385 MB`, low memory: `no`)
- **Screens:** Repeated background/foreground transitions, always on `page CHAT`
- **Error:**
  ```
  java.lang.OutOfMemoryError: Failed to allocate a 112 byte allocation with 4577680 free bytes and 4470KB until OOM, target footprint 536870912, growth limit 536870912; giving up on allocation because <1% of heap free after GC.
  	at android.util.LongArray.ensureCapacity(LongArray.java:143)
  	at android.view.accessibility.AccessibilityNodeInfo.addChildInternal(AccessibilityNodeInfo.java:1826)
  	at x60.c(<hidden>:61)
  	at t60.J(<hidden>:590)
  	at z5.createAccessibilityNodeInfo(<hidden>:3)
  ```
- **Diagnosis:** Accessibility prefetch is only the 112-byte victim. Real cause is 507 MB of live Java heap retained/spiked by AGY chat bypasses + long-uptime retainers (see **Fix 3**).

---

### Crash 2 — `Base64.decode` (~2 MB) on `main` Thread During `LazyColumn` Measure (`511 / 512 MB` in `2 min 50 s`)
- **Device / OS:** OPPO CPH2015, Android 9 (API 28), `arm64-v8a`
- **Thread:** `main` · **Uptime:** `2 min 50 s` · **On screen:** `yes` · **Open chat agent:** `AGY`
- **Memory:** `used 511 MB of max 512 MB` (phone: `1172 MB free of 3734 MB`, low memory: `no`)
- **Screens:** Only `page CHAT` (app launched 16:50:30 -> background 16:50:55 -> foreground 16:51:20 -> crash 16:53:19)
- **Error:**
  ```
  java.lang.OutOfMemoryError: Failed to allocate a 2052224 byte allocation with 1531336 free bytes and 1495KB until OOM, max allowed footprint 536870912, growth limit 536870912
  	at android.util.Base64.decode(Base64.java:171)
  	at android.util.Base64.decode(Base64.java:136)
  	at android.util.Base64.decode(Base64.java:118)
  	at b88.j(<hidden>:570)        // MessageBubble.kt -> UserMessageImageItem (L1266 / L1273)
  	at b88.k(<hidden>:587)        // MessageBubble.kt -> UserMessageImagesGrid (L1347 / L1360 / L1382)
  	at b88.g(<hidden>:181)        // MessageBubble.kt -> UserMessageBubble (L506)
  	...
  	at gb7.measure-3p2s80s(<hidden>:71)
  ```
- **Diagnosis:** Two issues colliding:
  1. `UserMessageImageItem` synchronously runs `Base64.decode(...)` on the main thread during Compose `measure` (even when `localUri` is already present) and holds the decoded `ByteArray` in Compose's `remember` slot table (see **Fix 2**).
  2. ~510 MB of Java heap was already filled in < 3 minutes while on `page CHAT` with `AGY` (see **Fix 3**).

---

### Crash 3 — `ByteArrayOutputStream.grow` Allocating **288 MB** on Background Thread (`303 / 512 MB`)
- **Device / OS:** INFINIX X6857B, Android 16 (API 36), `arm64-v8a`
- **Thread:** `<hidden>` · **Uptime:** `18 min 2 s` · **On screen:** `no (in background)` · **Open chat agent:** `AGY`
- **Memory:** `used 303 MB of max 512 MB` (phone: `2110 MB free of 7460 MB`, low memory: `no`)
- **Screens:** Repeated `BROWSER <-> CHAT` switches, then app backgrounded 3 minutes before crash
- **Error:**
  ```
  java.lang.OutOfMemoryError: Failed to allocate a 288280448 byte allocation with 16777216 free bytes and 208MB until OOM, target footprint 334579984, growth limit 536870912
  	at java.util.Arrays.copyOf(Arrays.java:4275)
  	at java.io.ByteArrayOutputStream.grow(ByteArrayOutputStream.java:120)
  	at java.io.ByteArrayOutputStream.ensureCapacity(ByteArrayOutputStream.java:95)
  	at java.io.ByteArrayOutputStream.write(ByteArrayOutputStream.java:156)
  	at java.io.OutputStream.write(OutputStream.java:127)
  	at v6.invoke(<hidden>:245)    // WebViewCdp.kt -> CdpSession.readLoop() (L189: message.write(payload))
  	at cmc.run(<hidden>:3)        // kotlin.concurrent.thread(name = "cdp-$targetId") (L158)
  ```
- **Diagnosis (100% confirmed):**
  - Thread name is `"cdp-$targetId"` (`WebViewCdp.kt:158`), which is `"cdp-"` + 32-char hex targetId = **36 chars** matching `CrashReportScrubber.longSecret = \b[A-Za-z0-9_\-+/=]{32,}\b` (`CrashReportScrubber.kt:18`) -> explains `Thread: <hidden>`.
  - `288,280,448 > MAX_FRAME (256 MB = 268,435,456)` proves `ByteArrayOutputStream` doubled from `144,140,224` bytes (~137.5 MB) to `288,280,448` bytes (~275 MB) across fragmented frames or an unshrunk buffer (see **Fix 1**).

---

## Detailed Fix Plan (Pros, Cons, and Exact Code Locations)

### Fix 1: Browser DevTools (CDP) Buffer Limits — *Fixes Crash 3*

**Files:**
- `app/src/main/java/ai/antigem/ui/browser/mcp/WebViewCdp.kt` (L55, L157–L203, L304, L409)
- `app/src/main/java/ai/antigem/ui/browser/mcp/CdpBrowserMux.kt` (L77–L107, L182)

**Root causes:**
1. `WebViewCdp.MAX_FRAME` is `256L * 1024 * 1024` (256 MB) and `CdpBrowserMux.kt:182` uses `256L shl 20` (256 MB)—far too large for a 512 MB Java heap once converted to UTF-16 `String` + `JSONObject`.
2. `WebViewCdp.readLoop()` only checks `if (length > MAX_FRAME)` per individual WebSocket frame, **not** cumulative `message.size() + length` across fragmented frames; and non-continuation opcodes (`0x1` / `0x2`) never reset `message`.
3. `val message = ByteArrayOutputStream()` is allocated once for the lifetime of the tab's CDP thread, and `message.reset()` never shrinks its internal `byte[]`.
4. `BrowserCdp.attach()` (`WebViewCdp.kt:409`) enables `Network.enable` permanently (even in background), and `NetworkLog.onEvent()` (`WebViewCdp.kt:304`) only ignores `data:` / `blob:` URLs *after* `readLoop()` already buffered and JSON-parsed the entire payload.

**Changes to make:**
1. Lower `MAX_FRAME` / cumulative `MAX_MESSAGE` in `WebViewCdp.kt` to a safe cap (e.g. `16L * 1024 * 1024`, 16 MB) and in `CdpBrowserMux.kt` to e.g. `32L shl 20` (32 MB).
2. In `WebViewCdp.readLoop()`:
   - Check `length < 0` and cumulative `message.size() + length > MAX_MESSAGE`.
   - On `opcode == 0x1` or `0x2`, reset `message` before writing (start of a new message); only append without reset on continuation `opcode == 0x0`.
   - After `fin` (`dispatch(text)`), if `message.size() > 256 * 1024` (or backing buffer grew big), replace `message = ByteArrayOutputStream()` so the oversized `byte[]` can be GC'd instead of staying pinned forever.
   - Guard against `OutOfMemoryError` (or oversized frames) cleanly by closing the CDP session instead of crashing the whole app process.
3. Review `Network.enable` params in `BrowserCdp.attach()` (`maxTotalBufferSize`, `maxResourceBufferSize`, `maxPostDataSize`) so DevTools doesn't buffer huge resource bodies unnecessarily.

**Pros:**
- Directly eliminates Crash 3 (`288 MB ByteArrayOutputStream` OOM).
- Releases large CDP buffers right after use instead of pinning them for the tab's lifetime (including in background).
- Reduces baseline RAM when switching between `CHAT` and `BROWSER`.

**Cons / Trade-offs:**
- Any single CDP message exceeding the cap (16 MB in `WebViewCdp`, 32 MB in `CdpBrowserMux`) will fail and close/reconnect that tab's DevTools socket.
  - Normal Browser MCP calls won't hit 16 MB (`evalJs` truncates at 100k chars; JPEG screenshots are `< 1 MB`).
  - Edge case: a rogue `evalJs` returning > 16 MB (e.g. full HTML of a base64-heavy page) or an external Playwright/Puppeteer client requesting a massive > 32 MB uncompressed full-page PNG will get a CDP error instead of crashing the app.
- Replacing `ByteArrayOutputStream` after big messages does one tiny extra allocation on the next message (negligible).

---

### Fix 2: Stop Main-Thread `Base64.decode` & Eliminate Duplicate Image Copies — *Fixes Crash 2*

**Files:**
- `app/src/main/java/ai/antigem/ui/components/MessageBubble.kt` (L1229–L1317, L1340–L1397)
- `app/src/main/java/ai/antigem/ui/components/AgentToolCallCard.kt` (L434–L456)
- `app/src/main/java/ai/antigem/ui/components/FullScreenImageDialog.kt` (L75–L90)
- `app/src/main/java/ai/antigem/domain/chat/TrajectoryEngine.kt` (L392–L404, L2233–L2294)
- `app/src/main/java/ai/antigem/data/agent/agy/AgyChatBackend.kt` (L2061, L2120–L2145)
- `app/src/main/java/ai/antigem/data/remote/services/AgyProjectService.kt` (L98–L119)

**Root causes:**
1. In `MessageBubble.kt:1259–1281` (`UserMessageImageItem`), `!attachment.base64.isNullOrBlank()` is checked **before** `finalUri.isNotBlank()`, so even when `localUri` (`content://` or `file://`) already exists, Compose synchronously calls `android.util.Base64.decode(...)` on the main thread during layout/measure and retains the decoded `ByteArray` in Compose's `remember` slot table. (Same main-thread `Base64.decode` anti-pattern exists in `AgentToolCallCard.kt:442` and `FullScreenImageDialog.kt:82`.)
2. `UserMessageImagesGrid` (`MessageBubble.kt:1347, 1360, 1382`) passes `sizePx = null`, letting Coil decode full-res bitmaps for small 110–180dp grid tiles.
3. Base64 / `data:image/` still slips into AGY user messages via 4 gaps:
   - `AgyChatBackend.sendMessage()` (`L2061`) passes `currentAtts` (with `base64` from `ChatViewModel.kt:1432`) straight to `trajectoryEngine.submitUserPrompt(...)` without stripping/storing `base64`.
   - `ChatViewModel.addExplorerFiles()` (`L1523–L1534`) sets `reference = true` + `base64`, which `InlineMediaStore.stored()` (`L119`) skips.
   - `TrajectoryEngine.extractUserAttachments()` (`L2237–L2293`) doesn't offload `data:image/` when it arrives in `uri` (with `base64 == null`), and `L2240` converts `media.inline_data` bytes -> base64 `String` -> `Base64.decode` inside `InlineMediaStore` instead of using `InlineMediaStore.fileForBytes(...)` directly (unlike `toolImages()` at `L2135`).
   - `AgyChatBackend.sendMessage()` (`L2120–L2145`) passes the full-size `b64` twice (`base64Data = b64` **and** `thumbnailBase64 = b64`), decoded twice into `ByteString` in `AgyProjectService.kt:105–107`.

**Changes to make:**
1. In `UserMessageImageItem`, `AgentToolCallCard`, and `FullScreenImageDialog`:
   - Prefer `finalUri` (`content://` / `file://` / `http(s)://`) **before** `attachment.base64`.
   - Never run `Base64.decode(...)` synchronously inside `remember(...)` on the main thread. If only `base64` or `data:image/` exists, offload it to a cached `File` via `InlineMediaStore.fileFor(...)` / `storedDataUri(...)` inside `LaunchedEffect` on `Dispatchers.IO`, and pass that `File` to Coil.
   - Pass thumbnail `sizePx` in `UserMessageImagesGrid` (e.g. `720` for single 180dp tile, `480` for multi-image 110–130dp grid tiles; full-screen viewer remains full-res).
2. In `TrajectoryEngine.extractUserAttachments()`:
   - Use `InlineMediaStore.fileForBytes(media.inline_data.toByteArray(), mime)` directly (no `.base64()` -> `Base64.decode()` round-trip).
   - Offload `data:image/` strings arriving in `media.uri` / `img.uri` through `InlineMediaStore.storedDataUri(...)`.
3. In `AgyChatBackend.sendMessage()`:
   - Pass display copies with `base64 = null` (or stored via `InlineMediaStore` when `localUri` is absent) into `trajectoryEngine.submitUserPrompt(...)`.
   - Stop sending the full-size image twice as `thumbnailBase64` / `thumbnail` (either omit or generate a tiny thumbnail if desktop/web AGY needs one).

**Pros:**
- Eliminates main-thread `Base64.decode` OOMs and scrolling jank on image messages.
- No decoded `ByteArray`s pinned in Compose's `remember` slot table.
- Cuts peak RAM roughly in half when sending images and avoids wasted base64 round-trips.
- Less Coil cache churn from grid thumbnails.

**Cons / Trade-offs:**
- **1–2 frame placeholder flash** in the fallback case where an image *only* exists as `base64`/`data:image/` and isn't in `InlineMediaStore` yet (because decoding/writing moves off the main thread to `Dispatchers.IO`). Cached by hash thereafter.
- **Thumbnail field in AGY RPC:** if we omit `thumbnailBase64` in `saveMediaAsArtifact` / `AgyMediaItem`, verify whether desktop/web Antigravity UI requires `thumbnail` or falls back to `uri`/`inline_data`. (Safer option if unsure: generate a small ~200 px JPEG thumbnail instead of sending the full 2–3 MB image twice.)
- Grid `sizePx` must stay high enough (`720` single / `480` multi) so previews stay crisp on high-DPI screens.

---

### Fix 3: Plug AGY Full-History Heap Bypasses & Long-Uptime Retainers — *Fixes Crash 1 & 510 MB Heap Fill Behind Crash 2*

#### 3a. `MemorySync` bypassing pagination and downloading FULL unpreviewed chats for **ALL 5 agents** (ON BY DEFAULT)
- **Files:**
  - `app/src/main/java/ai/antigem/data/memory/MemorySync.kt` (L58–L88, L118–L151)
  - `app/src/main/java/ai/antigem/data/memory/AgentMemory.kt` (L31–L45)
  - `agy_ide_bridge/pkg/memory/history.go` (L42–L94)
  - `app/src/main/java/ai/antigem/data/remote/services/AgyConversationService.kt` (L296–L307)
  - `app/src/main/java/ai/antigem/data/agent/claude/ClaudeChatBackend.kt` (L1025–L1031)
  - `app/src/main/java/ai/antigem/data/agent/opencode/OpenCodeChatBackend.kt` (L1194–L1208)
  - `app/src/main/java/ai/antigem/data/agent/codex/CodexChatBackend.kt` (L1260–L1268)
  - `app/src/main/java/ai/antigem/data/agent/dsh/DshChatBackend.kt` (L1123–L1128)
- **Why this bug happens (exact mechanism):**
  1. `AgentMemory` is **ON by default** for all agents (`AgentMemory.kt:31–34`), while `saveHistory` ("Save chat history") is **OFF by default** (`L42–L44`).
  2. In `agy_ide_bridge/pkg/memory/history.go:59–87`:
     - When `saveHistory == false`, the bridge writes **no history file at all**—it *only* scans assistant replies for new ```` ```antigem-memory ```` blocks (skipping already-applied blocks by hash).
     - When `saveHistory == true`, `writeHistoryLocked` overwrites the entire chat's `.md` history file from `req.Turns` (containing **plain text only**: `user` + `assistant` + `summary`; `MemorySync.turnsOf()` discards all tool calls, diffs, thinking, and images).
  3. Because `writeHistoryLocked` overwrote the whole file, when pagination was added (`8fe846fc`), `MemorySync.messagesOf()` (`L120`) added `!vm.hasOlderMessages(c.id)` so a paginated screen wouldn't truncate the saved `.md` file.
  4. **The bug:** `MemorySync.sync()` (`L78–L84`) calls `messagesOf(c)` **before** checking `saveHistory`! So on **any long paginated chat** (`hasOlderMessages == true`), **2.5 s after opening** and **1.5 s after every turn finishes**, `MemorySync` bypasses pagination and downloads the **entire unpreviewed history**—even when `saveHistory == false` and the chat has zero memory blocks!
  5. **Affects ALL 5 non-local agents** (only `LOCAL` is skipped):
     - **AGY** (`MemorySync.kt:130`, `AgyConversationService.kt:296–307`): `getCascadeTrajectorySteps(c.id)` -> **all steps 0..end, `UNSPECIFIED` full verbosity** (every diff, viewed file, full tool output, raw inline image/audio `ByteString`), then `TrajectoryEngine(toolPreviews = false).ingestStepsDirect(steps)` (no previews, decodes/writes inline media via `InlineMediaStore`).
     - **Claude Code** (`ClaudeChatBackend.kt:1025–1031`): `client.history(id, full = true)` -> **entire JSONL history**, no `tailBytes`, no `previews`.
     - **OpenCode** (`OpenCodeChatBackend.kt:1194–1208`): loops up to **10 pages × 200 messages** (2,000 messages), **no `antigem_preview=1`**.
     - **Codex** (`CodexChatBackend.kt:1260–1268`): `thread/turns/list` with `limit = 100`, **`itemsView = "full"`**, no `preview` (even though `itemsView = "summary"` already contains all user prompts + final replies!).
     - **DeepSeek Harness (DSH)** (`DshChatBackend.kt:1123–1128`): `client.transcript(id)` -> **entire transcript**, no `tail`, no `maxBytes`, no `previews`.
- **Changes to make:**
  - **Option A — App-only fix (for ALL 5 agents):**
    1. **When `saveHistory == false` (default) and the chat is open on screen:** always reuse `vm.messages.value` regardless of `vm.hasOlderMessages(c.id)` — **0 bytes fetched, 0 extra RAM** across all 5 agents!
    2. **When `saveHistory == false` and a background chat finishes:** fetch only the newest tail with previews/summary enabled:
       - AGY: `GetCascadeTrajectoryStepsRequest(step_offset = (c.stepCount - 60).coerceAtLeast(0), trajectory_verbosity = PROD_UI)` and read `user_input` / `planner_response.response` directly without `TrajectoryEngine`.
       - Codex: `itemsView = "summary"` (tail turns only).
       - Claude / OpenCode / DSH: small tail page with `previews = true` (since `MemorySync` throws away all tool outputs anyway!).
    3. **When `saveHistory == true` (needs full chat text):** never fetch full tool outputs / diffs / media just to discard them in `turnsOf()`:
       - AGY: request with **`CLIENT_TRAJECTORY_VERBOSITY_PROD_UI`** and extract `MemoryBridgeClient.Turn` (`user_input` + `planner_response.response`) directly from `Step`s without constructing `TrajectoryEngine` (no tool calls, no `InlineMediaStore`).
       - Codex: use **`itemsView = "summary"`** (user prompts + final replies only, ~10–15× smaller than `"full"`).
       - Claude / OpenCode / DSH: pass **`previews = true`** (or `&antigem_preview=1`) when loading for `MemorySync` so giant tool outputs/diffs aren't transferred and parsed only to be thrown away.
  - **Option B — Bridge-side AGY sync / incremental history (optional follow-up for `saveHistory == true` on giant chats):**
    - Add a bridge endpoint (e.g. `POST /api/memory/sync-agy`) where the phone sends only `{chat_id, title, project, history}` (~200 bytes) and `agy_ide_bridge` streams `GetCascadeTrajectorySteps` directly from `127.0.0.1:<hubPort>` (like `agy_ide_bridge/pkg/handlers/agy_step.go` does) extracting only user/assistant text—**0 MB on Android Java heap** even for 5,000-step AGY chats (with fallback to Option A on older bridges).
    - Longer term, `pkg/memory/history.go` could also support appending/updating individual turns instead of requiring the phone to send the entire chat on every sync.
- **Pros:**
  - **Biggest single RAM reduction across ALL 5 agents (especially AGY).** Eliminates silent multi-hundred-MB spikes 2.5 s after opening any long chat and 1.5 s after every turn.
  - Cuts CPU, GC churn, and network traffic (especially in Server / Connect-to-PC mode).
- **Cons / Trade-offs:**
  - With `saveHistory == false`, if a very old `antigem-memory` block was written on another machine > 120 steps (or > 1 page) back before opening on the phone, it wouldn't be retroactively scanned on open (only blocks in the loaded tail are scanned).
  - With `saveHistory == true` using AGY `PROD_UI`, compaction checkpoint steps omit `session_summary` in `PROD_UI`, so saved history markdown files won't include compaction summary dividers (all user prompts and assistant replies remain intact).

#### 3b. `getCheckpoint` downloading `stepIndex..end` at full verbosity
- **Files:** `app/src/main/java/ai/antigem/data/remote/services/AgyConversationService.kt` (L281–L291)
- **Root cause:** Unlike `getFullStepCandidates` right above it (`L246–L259`), `getCheckpoint` does not call `bridgeStepCandidates(cascadeId, stepIndex)` (`/api/agy/step`, which streams on the bridge and sends only that single step) and instead requests `GetCascadeTrajectorySteps(step_offset = stepIndex, verbosity = UNSPECIFIED)` with no end limit—downloading every step from `stepIndex` to the end of the chat for **every** checkpoint.
- **Changes:** Try `bridgeStepCandidates(cascadeId, stepIndex)` first in `getCheckpoint`, falling back to the direct hub RPC only when the bridge doesn't answer.
- **Pros:** Shrinks each checkpoint fetch from potentially 50–300 MB down to a few KB using the already-tested `/api/agy/step` bridge handler.
- **Cons / Trade-offs:** Essentially none; transparent fallback if bridge is old/offline.

#### 3c. Cold-start pagination race + unpaged metadata + step-based `trimToNewest`
- **Files:**
  - `app/src/main/java/ai/antigem/data/agent/agy/AgyChatBackend.kt` (L854–L861, L1532–L1537, L3324–L3328)
  - `app/src/main/java/ai/antigem/data/remote/services/AgyChatService.kt` (L257–L271)
- **Root causes:**
  1. On cold launch / reconnect (`L854–L861`), `startPersistentStream(curId)` runs before `syncAgyConversations` populates `_conversations`, so `stepCount` (`L1532`) is `0` -> `stepsPage = null` -> Chunk 0 downloads the **entire chat from step 0**.
  2. `StreamAgentStateUpdatesRequest` (`AgyChatService.kt:263–269`) sets `initial_steps_page_bounds` but leaves `initial_generator_metadatas_page_bounds` and `initial_executor_metadatas_page_bounds` unset, so all historical generator/executor metadatas still arrive whole in Chunk 0 (also noted in `docs/chat_fixes/PROGRESS.md` Probe P1).
  3. `AgyChatBackend.trimToNewest()` (`L3324–L3328`) only trims when `_messages.value.size > 80`, so an agentic chat with 20–40 turns (40–80 messages) but 1,000+ steps never trims.
- **Changes:**
  - Wait briefly (bounded timeout, e.g. 1–2 s) for initial summaries or use `_currentConversation.value?.stepCount` before starting `startPersistentStream` when `stepCount == 0` on a known conversation.
  - When `stepsPage != null`, bound `initial_generator_metadatas_page_bounds` (empty/minimal slice, since `TrajectoryEngine` doesn't use `generator_metadatas`) and `initial_executor_metadatas_page_bounds` (recent tail only), with a safe fallback to unset metadata bounds if an older hub rejects them.
  - Also trigger `trimToNewest()` when loaded step count exceeds `OPEN_STEPS + OLDER_STEPS`.
- **Pros:**
  - Prevents cold-start full-history download on long AGY chats.
  - Shrinks Chunk 0 size by dropping unused historical generator/executor metadata.
  - Ensures `trimToNewest()` actually frees memory in long agentic AGY chats with few messages but many steps.
- **Cons / Trade-offs:**
  - `initial_generator_metadatas_page_bounds` / `initial_executor_metadatas_page_bounds` have not been phone-tested across all `agy` daemon versions yet -> **must** keep fallback if hub rejects or returns incomplete frame.
  - Brief cold-start wait for summaries adds ~100–300 ms before stream starts (mitigated by `ChatTails` already showing the cached tail).
  - More active `trimToNewest()` means scrolling back up after sitting idle 20 s at the bottom re-fetches older pages.

#### 3d. Finalize `TrajectoryEngine.activeStepsMap` on idle + cap `SystemNotice` / `taskResults`
- **Files:** `app/src/main/java/ai/antigem/domain/chat/TrajectoryEngine.kt` (L122, L563–L579, L869–L893, L901–L946, L1017–L1044, L1438–L1457)
- **Root causes:**
  1. `finalizeActiveTurn()` is only called on the *next* user prompt, never when `daemonIdle` becomes `true`. So `activeStepsMap` and `stepBlocksCache` retain every raw Wire protobuf `Step` of the last turn (uncut outputs, inline media `ByteString`s, unknown fields) indefinitely while idle.
  2. `SystemNotice` blocks and `taskResults` (subagent / background task outputs) bypass `previewLongOutputs()` and are appended full-length onto tool cards *after* previewing.
- **Changes:**
  - Call `finalizeActiveTurn()` when `daemonIdle && !hasPendingInteraction && activeStepsMap.isNotEmpty()`, and clear `stepBlocksCache`.
  - **Important edge-case fix:** if the *same* turn later receives additional steps without a new `USER_INPUT` (e.g. a background task wakes the agent), `buildTurns()` (`L1017–L1035`) merges blocks with `existingTurn` in `completedTurns`—make sure `tokenUsage` is merged with `existingTurn.tokenUsage` instead of overwriting it with only the new `activeStepsMap.values`.
  - When `toolPreviews = true`, preview-cut long `SystemNotice` blocks (hooked into `loadFullStep` so opening the card still loads full text) and cap stored `taskResults` strings.
- **Pros:**
  - Releases raw protobuf `Step` objects and `stepBlocksCache` as soon as a reply finishes instead of pinning them for hours.
  - Prevents huge subagent/background task outputs from bypassing `toolPreviews`.
- **Cons / Trade-offs:**
  - Must carefully merge `tokenUsage` (and `createdAt`/`modelId`) if a finalized turn resumes with late steps in the same turn.
  - Very long `SystemNotice` / `taskResults` cards require tapping to load full text (same UX as other tool cards).

#### 3e. Long-uptime retainers (`ChatTails.written`, `IdeDaemonManager._logs`, `WebSocketGrpcClient`)
- **Files:**
  - `app/src/main/java/ai/antigem/ui/chat/ChatTails.kt` (L62, L265, L303, L336)
  - `app/src/main/java/ai/antigem/data/daemon/IdeDaemonManager.kt` (L313–L317)
  - `app/src/main/java/ai/antigem/data/remote/core/hubws/WebSocketGrpcClient.kt` (L207, L232)
- **Root causes:**
  1. `ChatTails.written` keeps a strong reference to `msgs.last()` (a full `ChatMessage` with `toolCalls` & text) for **every chat ever opened/backgrounded**, never cleared by `trimMemory()` or `prune()`.
  2. `IdeDaemonManager._logs` appends indefinitely with no cap.
  3. `WebSocketGrpcClient.kt:207` uses `Channel<R>(Channel.UNLIMITED)` on streaming calls, allowing frames to pile up unboundedly in Java heap if the consumer lags behind.
- **Changes:**
  - `ChatTails.written`: store `WeakReference<ChatMessage>` (or `(last.id, last.content.hashCode(), msgs.size)`) instead of a strong `ChatMessage`, and cap/prune old entries.
  - `IdeDaemonManager._logs`: cap to the newest e.g. 500 lines.
  - `WebSocketGrpcClient`: use a bounded channel (e.g. capacity `64`) and if `trySend` fails (overflow), cancel/close that single stream with `UNAVAILABLE` so the caller reconnects cleanly—**never** block OkHttp's shared WebSocket reader thread.
- **Pros:**
  - Stops slow multi-day heap accumulation (Crash 1's 91h uptime).
  - Prevents WebSocket stream backpressure OOMs without stalling multiplexed calls.
- **Cons / Trade-offs:**
  - `ChatTails.written` with `WeakReference`: if GC reclaims an old `ChatMessage` and that chat is later revisited unchanged, it may do one harmless redundant disk tail write off the main thread.
  - `IdeDaemonManager._logs` only keeps the latest 500 log lines.
  - `WebSocketGrpcClient` overflow causes that slow stream to reconnect rather than buffer endlessly.

---

## Suggested Implementation Order for Next Chat

1. **Low-risk, high-impact first:**
   - [ ] **Fix 1:** `WebViewCdp.kt` & `CdpBrowserMux.kt` (cumulative message cap, buffer replacement after big messages, opcode reset)
   - [ ] **Fix 2:** `MessageBubble.kt` / `AgentToolCallCard.kt` / `FullScreenImageDialog.kt` (off-main-thread base64 -> `InlineMediaStore`, `finalUri` priority, grid `sizePx`) + `TrajectoryEngine.extractUserAttachments` (`fileForBytes`, `storedDataUri`) + `AgyChatBackend.sendMessage` (strip `base64` on `submitUserPrompt`)
   - [ ] **Fix 3a:** `MemorySync.kt` + all 5 agent backends (`AgyConversationService`, `ClaudeChatBackend`, `OpenCodeChatBackend`, `CodexChatBackend`, `DshChatBackend`): reuse `vm.messages.value` on screen when `saveHistory == false` (no full fetch for any agent); tail-only for background chats when `saveHistory == false`; slim/preview/summary modes (`PROD_UI` direct step text extraction for AGY, `itemsView = "summary"` for Codex, `previews = true` for Claude/OpenCode/DSH) when `saveHistory == true` (and optionally Option B bridge-side AGY sync)
   - [ ] **Fix 3b:** `AgyConversationService.getCheckpoint` (try `bridgeStepCandidates` `/api/agy/step` first)
   - [ ] **Fix 3e:** `ChatTails.written` weak ref/fingerprint + `IdeDaemonManager._logs` cap
2. **Medium-care items (decide preferences before editing):**
   - [ ] **Fix 2 (thumbnail):** decide whether to omit `thumbnailBase64` or generate a small ~200 px JPEG thumbnail in `AgyChatBackend.sendMessage`
   - [ ] **Fix 3c:** cold-start summary wait + metadata `Slice` bounds with fallback + step-count trigger in `AgyChatBackend.trimToNewest`
   - [ ] **Fix 3d:** `TrajectoryEngine.finalizeActiveTurn()` on idle (with `tokenUsage` merge safeguard) + previewing `SystemNotice` / capping `taskResults`
   - [ ] **Fix 3e (WebSocket):** bounded channel + reconnect-on-overflow in `WebSocketGrpcClient.kt`
3. **Verification:**
   - Run compile check only (per `AGENTS.md`: no release builds, no emulator, no `gradlew install*`).
