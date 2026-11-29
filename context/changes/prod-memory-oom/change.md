---
change_id: prod-memory-oom
title: Production backend grows in memory and is OOM-killed every 1–2 days
status: implementing
created: 2026-11-29
updated: 2026-11-29
archived_at: null
---

## Notes

Linear: DEV-65 (backend, Bug, High) — branch `thedariusz/dev-65-backend-na-produkcji-puchnie-w-pamieci-i`.

Fly machine (512 MB) hangs after ~1–2 days of uptime, then is OOM-killed (`exit_code=137, oom_killed=true` on 2026-11-27 20:14 UTC; second hang 2026-11-29 16:18–16:52, manual restart). Dockerfile runs `-XX:MaxRAMPercentage=70` → ~358 MB heap, ~150 MB left for native + OS. The slow onset points to a leak rather than plain under-provisioning; unknown whether heap or native memory grows. Suspect to check: the due-date reminder scheduler from DEV-63.

Done when: root cause known and fix deployed; ≥ 7 days with no `oom_killed` event and no synthetic-check gaps; JVM exits immediately on OOM (`-XX:+ExitOnOutOfMemoryError`) instead of hanging.

Next diagnostic: after ~12–24 h uptime, compare two `jcmd` snapshots (GC.heap_info, VM.native_memory summary — needs `-XX:NativeMemoryTracking=summary`, GC.class_histogram) a few hours apart.
