# Follow-up to oops.md

## History integrity

- Two same-day chats with matching title and eight-character ID prefix can share one file. Saving or deleting either affects both. Use independent paths and protect existing files when moving projects.
- After an edit, replacing B in A/B with X and adding C saves C but skips X. Detect changed exchanges and preserve the user's notes.
- A delayed A snapshot can erase B from A/B. Require a matching revision for replacement and distinguish a stale prefix from an intentional rewind.
- A failed state write followed by a successful no-op retry can leave the history missing on restart. Retry dirty metadata before acknowledging success.

## Performance and reliability

- History off should reuse the screen and bound background reads. DSH copied the log before trimming. A six-turn read allocated 11.1 MB over 100 synthetic turns and 28.6 MB over 1,000 for about 50 KB returned. Claude subagents ignored paging. AGY depended on a potentially stale step count.
- History on should append normal exchanges and handle title and last-reply changes without rereading the whole transcript. Full snapshots retained every extracted page and could exceed the 32 MiB request limit. Avoid rebuilding shared metadata for each append.
- Slow loading can miss synchronization. Memory fence matching should agree with the bridge, including mixed case.
- Limit queued browser data by bytes. Keep a usable image fallback on cache failure. Avoid unbounded AGY compatibility retries.

Track implementation and test evidence in [OOM_PROGRESS.md](OOM_PROGRESS.md).
