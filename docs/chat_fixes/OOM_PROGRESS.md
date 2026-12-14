# Chat memory fixes

Tracking the issues reported in `oops.md`. The original report stays unchanged.

- [x] 3a · Skip history reads for open chats with saving off. Limit background reads for all five agents.
- [x] 3a · Verify overlap and append new turns. Preserve manual edits, undo, rewinds, deletion and older bridge support.
- [x] 3b · Fetch checkpoint details through the single-step bridge.
- [x] 1 · Bound browser frames, fragmented messages and network capture.
- [x] 2 · Offload image decoding, size grid previews and remove duplicate AGY media.
- [x] 3c · Bound AGY startup and metadata, handle older hubs and trim by step count.
- [x] 3d · Release idle steps, preserve resumed turns and preview long notices and task results.
- [x] 3e · Bound retained chat tails, daemon logs and WebSocket queues.
- [x] Verify with bridge tests, debug Kotlin compilation and static checks. No emulator or release build.

## How saving works

With history off, memory sync uses the open screen even when it has older pages. Only complete, top-level memory fences from finished replies go to the bridge. The language tag is case-insensitive. Background completions request a recent page. Blocks outside that page are not scanned retroactively.

With history on, the app normally sends up to four recent exchanges from the screen. The bridge matches a stable prompt ID and a SHA-256 digest of that prompt and its replies. An exact repeat performs no history write. A match appends only the new turns. If a long turn fills a page, the app can page back to the saved prompt and ask the bridge to verify it. A separate `/api/memory/sync-tail` route keeps partial pages away from older bridges.

First saves, rewinds, undo and migration from older files can require a complete snapshot. A changed reply to the last verified prompt uses a revision check and the saved byte offset. A rename or corrected reply can be applied by streaming the existing prefix into an atomic replacement on the bridge. These operations still cost local file I/O. Ordinary exchanges append to the existing Markdown. Repeated appends to the same top chat on the same day skip rebuilding the index. The bridge journals changed chat metadata and merges it into the main state on other state changes or after 128 updates.

For larger snapshots Android spills text after 524,288 characters to a private temporary file and replays it in chronological order. The new bridge accepts a framed upload of up to 256 MiB with at most 200,000 messages and a 16 MiB line limit. It validates the final marker before applying the snapshot. Older bridges use the previous 32 MiB endpoint. The manual Markdown editor still has its original size limit. A large upload needs free temporary storage on the phone and bridge.

An edited history keeps user notes and adds the changed branch after a verified common prefix. The bridge stores the latest 16 exchange boundaries. A branch older than that can repeat earlier text when the prefix cannot be verified. A legacy filename collision is split before writing. An unedited chat can be rebuilt from its own source. Earlier overwritten notes cannot be recovered from the surviving file alone.

The AGY bridge projects the hub's PROD_UI response down to prompt and reply fields, retaining step positions. The upgraded bridge streams one projected step at a time and returns at most 60 recent steps for a background check. Legacy direct hubs need a known count for a background check. The compact history reader can omit compaction summaries that the hub leaves out. Claude Code, OpenCode and DeepSeek Harness request previews. Codex requests summary items.

## Other limits and compatibility

- Browser sessions accept messages up to 16 MiB, and the external DevTools multiplexer accepts up to 32 MiB. The multiplexer also limits running and queued browser commands to 32 MiB of wire data per connection. Oversized messages close the affected connection.
- Image tiles request 720 px for a single picture or 480 px for multiple pictures. AGY sends the original media without a second full-size thumbnail. An unwritable cache falls back to streaming base64 through Coil on its fetch dispatcher.
- A paginated AGY stream retries with corrected executor bounds or without metadata bounds on incompatible hubs. An unpaged retry requires a reported size within the requested window. A hub that ignores paging can still deliver an oversized initial response.
- An overloaded hub WebSocket stream closes with UNAVAILABLE. The reader remains available to other streams. Daemon logs retain the latest 500 entries.

## Initial verification

- Debug Kotlin compilation passed. The 50 Android test classes with available inputs had 247 passes and 2 skips, including all six new memory sync tests. The full suite also attempted nine CodexTranscriptTest cases. All failed at the resource lookup on line 22 because the recorded JSON and JSONL files are absent from `app/src/test/resources/codex`. The separate self-contained Codex summary test passed.
- Go tests passed for memory, handlers, Claude, OpenCode, DeepSeek Harness and Codex. Race checks and `go vet` passed for memory and handlers.
- A synthetic bridge check started with 1,000 saved exchanges and added one. The Go JSON snapshot was 1,121,104 bytes and the four-exchange request was 4,574 bytes. The same Markdown file grew by 1,065 bytes. Replaying the request added no duplicate.
- Source whitespace checks passed. The original report was left intact. No device or emulator run, release build, live cross-version compatibility test or Android heap profile was performed.

## Follow-up verification and fixes

The [follow-up report](oops-followup.md) records the additional failure cases. This checklist supersedes the initial status above.

- [x] Bound background reads and reduce transcript allocation.
- [x] Protect history files, edits, revisions and retry persistence.
- [x] Reduce replacement, metadata and large snapshot costs.
- [x] Recover delayed sync and detect mixed-case memory fences.
- [x] Bound browser queue bytes, restore image fallback and constrain AGY retries.
- [x] Run regression tests and allocation checks.


### Follow-up evidence

- Debug compilation succeeded. The 50 Android test classes with available fixtures recorded 251 passes and two skips. The nine recorded Codex replay cases remain excluded because their input files are absent.
- All six affected bridge packages passed fresh race-enabled tests and Go vet.
- New bridge tests cover filename collisions, migration, branch changes after edits, stale snapshots, intentional rewind, write failure and retry, torn journal recovery, reply replacement, rename and incomplete uploads. Claude subagent pages, DSH memory events and AGY framing have dedicated coverage.
- The DSH six-turn probe returned about 50 KB for both input sizes. Total Go allocations fell from 11.1 to 9.3 MB for 100 synthetic turns and from 28.6 to 9.6 MB for 1,000. This measures cumulative allocation. Compressed logs still require sequential scanning, and repeated requests can cost CPU.
- A 550-exchange streamed upload produced a 35,656,469-byte Markdown file, still listed after reopening the manager. The test used a 48 MiB Go soft memory target.
- Claude, DSH, Codex and OpenCode memory pages use a 12 MiB decompressed response ceiling. Codex and OpenCode reduce the requested page size on overflow. DSH and AGY have separate 8 MiB guards for oversized memory data. A single excessive turn can fail sync. The app logs the error and keeps the last saved history.
- No emulator, device heap profiling or live cross-version run was used. Run the updated client and bridge together for the new protocol.
