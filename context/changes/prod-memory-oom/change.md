---
change_id: prod-memory-oom
title: Production backend grows in memory and is OOM-killed every 1–2 days
status: implementing
created: 2026-11-29
updated: 2026-12-01
archived_at: null
---

## Notes

Linear: DEV-65 (backend, Bug, High) — branch `thedariusz/dev-65-backend-na-produkcji-puchnie-w-pamieci-i`.

Fly machine (512 MB) hangs after ~1–2 days of uptime, then is OOM-killed (`exit_code=137, oom_killed=true` on 2026-11-27 20:14 UTC; second hang 2026-11-29 16:18–16:52, manual restart). Dockerfile runs `-XX:MaxRAMPercentage=70` → ~358 MB heap, ~150 MB left for native + OS. The slow onset points to a leak rather than plain under-provisioning; unknown whether heap or native memory grows. Suspect to check: the due-date reminder scheduler from DEV-63.

Done when: root cause known and fix deployed; ≥ 7 days with no `oom_killed` event and no synthetic-check gaps; JVM exits immediately on OOM (`-XX:+ExitOnOutOfMemoryError`) instead of hanging.

Next diagnostic: after ~12–24 h uptime, compare two `jcmd` snapshots (GC.heap_info, VM.native_memory summary — needs `-XX:NativeMemoryTracking=summary`, GC.class_histogram) a few hours apart.

Phase 2 (2026-12-01): 37 h soak on v38, no restart. Budget computes to a −56 MB heap on 512 MB → gate **Does not fit**; on 1 GB the heap is 440 MB (Fits). Leak verdict: no leak by the plan's rule, but untracked native grew 24 → 54 MB. Owner rejected 1 GB (row 2.6) — re-plan Phase 3 for a 512 MB budget. See `measurements.md`.
