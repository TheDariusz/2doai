---
change_id: prod-memory-oom
title: Production backend grows in memory and is OOM-killed every 1–2 days
status: implementing
created: 2026-11-29
updated: 2026-12-01
archived_at: null
---

## Notes

Linear: DEV-65 (backend, Bug, High). Deploy 1 went out on `thedariusz/dev-65-backend-na-produkcji-puchnie-w-pamieci-i` (PR #83). Deploy 2 is on `thedariusz/dev-65-deploy-2`.

**Problem, as reframed** (`frame.md`). The Fly machine (512 MB, 461 MB `MemTotal`) froze after one to six days of uptime and was then OOM-killed (`exit_code=137, oom_killed=true` on 2026-11-27; a second freeze on 2026-11-29). It was not a heap leak. `-XX:MaxRAMPercentage=70` allowed the JVM a larger footprint than the machine has. The heap ceiling was never reached, so no `OutOfMemoryError` was ever thrown; the kernel stalled the process first while reclaiming file pages. The original premise (a slow leak, suspected in the DEV-63 reminder scheduler) did not hold. The first soak's leak verdict was **no leak**. Untracked native memory (glibc arenas) did grow, 24 → 54 MB, and Phase 4 watches it after `MALLOC_ARENA_MAX=2`.

**Fix.** A measured memory budget for 512 MB: a fixed 96 MB pre-touched heap; ceilings on metaspace, code cache and direct memory; the glibc arena cap; 512 MB swap; and a declared `on-failure` restart policy. Telemetry: the memory figures on every heartbeat plus the hourly `nmt_summary`. The safety net is a pressure watchdog that exits with code 70. Owner decision (2026-12-01): stay on 512 MB, 1 GB rejected. Numbers, budget and gates: [measurements.md](./measurements.md). No leak change was opened.

**Done when** (Phase 7): seven consecutive days of one uninterrupted Deploy 2 boot, with:

- no `oom_killed` exit;
- no synthetic-probe gap;
- no watchdog restart;
- no heartbeat gap;
- minimum `mem_available_mb` above 30;
- maximum `psi_full_avg60` below 10;
- the leak verdict over the week recorded with the extended rule.

Phase 4's 24 h soak must first show that the revised budget fits, untracked native at or below 39 MB in particular.
