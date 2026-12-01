# DEV-65 — Soak Measurements (Phase 2)

Source: Grafana Cloud Loki (`{service="2doai", env="prod"}`), Grafana Synthetic Monitoring,
`fly machine list/status -a 2doai`. Read on 2026-12-01 around 09:50 UTC. MemTotal is 461 MB (the frame's reading of
`/proc/meminfo` on the 512 MB machine; the heartbeat does not carry it).

## 1. Soak window

| | |
| --- | --- |
| Deploy | release **v38** (PR #83, squash `38f88e1`), machine `178120eda11548` started 2026-11-29T20:28:50Z |
| First heartbeat with memory fields | 2026-11-29T20:29:23Z |
| First `nmt_summary` | 2026-11-29T21:29:24Z (≈ 1 h after boot) |
| End of window | 2026-12-01T09:44:24Z (last heartbeat read), ≈ 37 h 15 min |
| Restarts in between | **none**: one `start` event in the Fly event log; 37 consecutive hourly `nmt_summary` lines; no `OutOfMemoryError` / `Terminating due to` / `Thread starvation` in Loki |
| Heartbeat completeness | `sum(count_over_time(… rss_mb > 0 [24h]))` = **288** (288 expected) |
| Synthetic probes | `min_over_time(probe_success{job="2doai"}[38h])`: London 1; Frankfurt **0 at 2026-11-29T20:30–20:34Z**, which is the v37 → v38 switchover itself (v37's last heartbeat 20:27:33Z, v38's first 20:29:23Z). No probe failure after boot: `[36h]` minimum is 1 on both probes |
| PSI | `max(psi_full_avg60)` = **0.03** (one sample, 2026-12-01T09:04:24Z); 0.0 everywhere else. The Fly kernel exposes PSI, so the *No PSI* gate does not apply |

Phase 1 row 1.7 note: `fly_instance_memory_swap_total` is not scraped into Grafana Cloud (no
series), so swap is evidenced by the machine itself instead: `swap_used_mb` = 1 on every heartbeat
since boot, which is non-zero only with swap configured. `fly machine list` shows `memory_mb: 512`
and `restart: {policy: on-failure, max_retries: 10}`.

## 2. Heartbeat fields — peak and steady state

Steady state = the last line read (2026-12-01T09:44:24Z). "Boot" = first line (20:29:23Z).

| Field | Boot | Peak (min for available) | Steady state | Trend |
| --- | ---: | ---: | ---: | --- |
| `heap_used_mb` | 59 | 80 | 52 | sawtooth, bounded |
| `heap_committed_mb` | 103 | 109 | 109 | ≤ 160 cap |
| `nonheap_committed_mb` | 148 | 165 | 165 | step growth |
| `metaspace_used_mb` | 113 | 123 | 123 | +10 over the window, in steps |
| `code_cache_used_mb` | 15 | 21 | 17 | bounded |
| `direct_mb` | 0 | 0 | 0 | flat |
| `threads` | 42 | 42 | 42 | flat |
| `rss_mb` | 344 | 380 | 380 | still rising |
| `rss_anon_mb` | 323 | 367 | 367 | **+44 MB**, decelerating |
| `rss_file_mb` | 21 | 21 | 12 | **reclaimed** 21 → 17 → 12 as anon grew |
| `mem_available_mb` | 81 | **36** (min) | 36 | falling: 81 → 57 (06 h) → 41 (18 h) → 36 |
| `swap_used_mb` | 1 | 1 | 1 | flat |
| `psi_full_avg60` | 0.0 | 0.03 | 0.0 | first non-zero at 37 h |

The file working set is being evicted to make room for anonymous growth. That is the reclaim
pattern from the frame, just slower: 36 MB available at 37 h, against ≤ 10 MB before each death.

## 3. NMT committed per category

| Category (MB) | Hour 1 (21:29Z) | Hour 6 (02:29Z) | End (09:29Z, 12-01) | Peak |
| --- | ---: | ---: | ---: | ---: |
| Java Heap | 113 | 113 | 113 | 113 |
| Metaspace | 102 | 103 | 106 | 106 |
| Code | 31 | 28 | 33 | 33 |
| Symbol | 26 | 25 | 26 | 26 |
| Class | 19 | 19 | 19 | 19 |
| Shared class space | 12 | 12 | 12 | 12 |
| Native Memory Tracking | 8 | 7 | 8 | 8 |
| Thread | 5 | 5 | 5 | 5 |
| Compiler | 1 | 0 | 0 | 1 |
| Synchronization | 1 | 1 | 1 | 1 |
| GC, Internal, Other, Arena Chunk, Tracing, Module, Safepoint, Serviceability, String Dedup, Object Monitors | 0 | 0 | 0 | 0 |
| **Total committed** | 321 | 319 | 328 | 328 |
| `heap_live_mb` | 45 | 41 | 43 | 45 |
| `rss_anon_mb` (same line) | 333 | 347 | 367 | 367 |
| Untracked = `rss_anon + vm_swap − (total − shared class space)` | 24 | 40 | 51 | **54** (2026-11-30T18:29Z) |

Metaspace and Code stepped up together once, at 2026-11-30T20:29Z (+3 MB each), the first use of a
code path ≈ 24 h after boot. The untracked gap more than doubled (24 → 54 MB) while NMT barely moved.

## 4. Budget table

MemTotal 461 MB. Rules copied from the plan; every cap is recomputed below from its measured peak.

| Pool | Measured peak | Cap | Rule applied |
| --- | ---: | ---: | --- |
| OS + Fly init | 58 | 60 | 461 − 367 − 36 = 58, rounded up to 10 |
| JVM file working set | 21 | 27 | 21 × 1.25 = 26.25 → 27 |
| Metaspace | 106 | 136 | 106 × 1.25 = 132.5, rounded up to 8 |
| Code cache | 33 | 56 | 33 × 1.5 = 49.5, rounded up to 8 (≥ 32) |
| Direct memory | 0 | 32 | 0 × 2 = 0 → minimum 32 |
| Thread stacks | 5 | 7 | 5 × 1.25 = 6.25 → 7 |
| Other JVM native | 55 | 69 | Σ peaks of Class 19, Symbol 26, NMT 8, Compiler 1, Synchronization 1, rest 0 = 55; × 1.25 = 68.75 → 69 |
| Untracked native | 54 | 88 | 54 × 1.5 = 81, rounded up to 8 |
| Safety margin | n/a (fixed) | 40 | fixed |
| **Sum of the rows above** | | **515** | |
| **Heap (`-Xmx` = `-Xms`)** | 45 (`heap_live_mb`) | **−56** | 461 − 515 = −54, rounded down to 8 |

Untracked native is above 40 MB, so on whichever machine size Phase 3 targets it also sets
`MALLOC_ARENA_MAX = "2"` in `fly.toml` `[env]`.

**Recomputed for 1 GB** (MemTotal ≈ 960 MB, the plan's figure; same rows, OS row kept at 60 until
measured on the larger machine): heap = 960 − 515 = 445 → **440 MB**. That is ≥ 128 and peak
`heap_live_mb` 45 ≤ 60 % × 440 = 264, so the gate is **Fits**.

As a cross-check, the pools *without* multipliers already add up to most of the machine:
58 + 21 + 106 + 33 + 0 + 5 + 55 + 54 + 113 (heap committed) = 445 of 461 MB. Today the machine
holds with ≈ 16 MB to spare, and the untracked and metaspace rows are still growing.

## 5. Leak verdict

Rule: heap half is within 10 % between hour 6 and the end, and NMT non-heap moves by less than 10 MB.

| Series | Hour 6 (02:29Z) | End (09:29Z) | Change | Threshold |
| --- | ---: | ---: | ---: | --- |
| `heap_live_mb` | 41 | 43 | +4.9 % | < 10 % ✓ |
| `nmt_total_committed_mb − nmt_java_heap_mb` | 206 | 215 | +9 MB | < 10 MB ✓ (borderline) |

**Verdict: no leak** by the plan's rule. Both halves are inside their thresholds. The non-heap half
passes by 1 MB, and the rule does not look at the series that actually grew: untracked native went
from 40 MB at hour 6 to 51 MB at the end, and from 24 to 54 MB at its peak. That pattern looks like
glibc arena fragmentation reaching a ceiling rather than a leak, but the rule cannot tell the two
apart. Phase 6 must keep watching untracked native after `MALLOC_ARENA_MAX=2`. If it still rises
after the arena cap, open a new change.

## 6. Gate taken

**Does not fit** on 512 MB: computed heap −56 MB < 128 MB. Per the plan, stop here. Phase 3 waits
for the owner's decision on scaling the `[[vm]]` to 1 GB (Progress row 2.6, under the approval rule
in `infrastructure.md`). On 1 GB the recomputed table above gives **Fits** with a 440 MB heap, and
Phase 3 proceeds with these caps plus `MALLOC_ARENA_MAX=2`.

Orthogonal gates: *No PSI* — not taken (PSI present). *Leak suspected* — not taken (see §5).

**Owner decision (2026-12-01): scaling to 1 GB rejected — the machine stays on 512 MB.** Phase 3 as
planned cannot proceed: its caps come from this table, which has no room for a heap on 512 MB. The
plan needs a re-plan for a 512 MB budget before Deploy 2 (row 2.4 stays open until a budget that fits
is on record).

## Revised budget (512 MB)

Recorded 2026-12-01 for Deploy 2 (Phase 3). It uses the revised rule in the plan's Phase 2 amendment,
applied to the first-soak peaks in §2–§3. Every budget row is rounded up to a whole MB. A budget row
counts **measured use**. A hard ceiling is a flag that stops a pool from growing past a point, and is
deliberately higher than the row, so it is not added to the sum.

| Pool | Measured peak | Budget row | Rule applied | Hard ceiling (flag) |
| --- | ---: | ---: | --- | --- |
| OS + Fly init | 58 | 60 | steady state 461 − 367 − 36 = 58, rounded up to 10 | — |
| JVM file working set | 21 | 21 | peak `rss_file_mb`, no multiplier | — |
| Metaspace | 106 | 117 | 106 × 1.1 = 116.6 | `-XX:MaxMetaspaceSize=160m` (123 × 1.25 = 153.75, rounded up to 8; see the note below) |
| Code cache | 33 | 37 | 33 × 1.1 = 36.3 | `-XX:ReservedCodeCacheSize=48m` |
| Direct memory | 0 | 0 | 0 × 1.1 | `-XX:MaxDirectMemorySize=32m` |
| Thread stacks | 5 | 6 | 5 × 1.1 = 5.5 | `server.tomcat.threads.max=20` |
| Other JVM native | 55 | 61 | (Class 19 + Symbol 26 + NMT 8 + Compiler 1 + Synchronization 1) × 1.1 = 60.5 | — |
| Safety margin | n/a | 20 | fixed | — |
| Heap | 45 (`heap_live_mb`) | 96 | fixed; 45 ≤ 60 % × 96 = 57.6 ✓ | `-Xms96m -Xmx96m -XX:+AlwaysPreTouch` |
| **Sum without untracked native** | | **418** | | |
| Untracked native | 54 | **≤ 43** (allowance) | 461 − 418 = 43, so the peak × 1.1 must be ≤ 43, which means a **peak of 39 MB or less** | `MALLOC_ARENA_MAX=2` (bounds arena count, not bytes) |

On the first soak's own numbers, untracked native is 54 × 1.1 = 59.4, rounded up to 60, and the sum
is 478 MB, which is more than 461. **The budget fits only if the arena cap brings untracked native to
39 MB or less.** This is a projection, not a proof: Phase 4 re-measures it on Deploy 2, and its gate
lists the correction levers if the cap is not enough.

**Metaspace ceiling correction (PR #86 review, 2026-12-01).** The ceiling was first set to 136m from
NMT `Metaspace` alone (106 MB). That NMT row is non-class metaspace only; compressed class space is
the separate NMT `Class` row (19 MB). `-XX:MaxMetaspaceSize` caps the two together, about 125 MB
committed, and the heartbeat's `metaspace_used_mb` (the same pool) peaked at 123 MB and was still
stepping up. 136m left about 10 % headroom instead of × 1.25, so the ceiling is now 123 × 1.25 =
153.75, rounded up to 8: **160m**. The budget rows do not change: the Metaspace row counts non-class
use and class space is already inside "Other JVM native", and ceilings are not added to the sum.

Flag values and where each one comes from:

| Setting | Value | Source row |
| --- | --- | --- |
| `-Xms` = `-Xmx` (Dockerfile) | 96m | Heap |
| `-XX:+AlwaysPreTouch` (Dockerfile) | on | Heap: claimed at boot, so the footprint is flat from the start |
| `-XX:MaxMetaspaceSize` (Dockerfile) | 160m | Metaspace ceiling (non-class + class space) |
| `-XX:ReservedCodeCacheSize` (Dockerfile) | 48m | Code-cache ceiling (peak 33 + room for first-use compilation; under 240 MB, so one non-segmented heap) |
| `-XX:MaxDirectMemorySize` (Dockerfile) | 32m | Direct-memory ceiling (must never be the binding limit: a "Direct buffer memory" OOM bypasses `ExitOnOutOfMemoryError`) |
| `server.tomcat.threads.max` (application.properties) | 20 | Thread stacks |
| `MALLOC_ARENA_MAX` (fly.toml `[env]`) | 2 | Untracked native |
| `app.memory-watchdog.floor-mb` (default) | 20 | (margin 20 + file working set 21) / 2 = 20.5, rounded down |
| Container check `docker stats` limit | < 381 MB | 461 − OS row 60 − margin 20 |

### Container check 3.5 (2026-12-01, local)

The Deploy 2 image ran under `docker run --memory=461m --memory-swap=461m -e MALLOC_ARENA_MAX=2`, with
the dev datasource on a throwaway `postgres:18` (port 5432 was taken by another project). Liveness
was `UP` 6 s after start, so the Fly check's 30 s `grace_period` stays as it is.

| Reading | Value | Verdict |
| --- | ---: | --- |
| Boot heartbeat `heap_committed_mb` | 92 | The heap is fixed at 96. The management bean's heap figure under SerialGC leaves out one survivor space (about 3 MB at this size), so 92 is what a fixed 96 MB heap reports. NMT's Java Heap category is the 96 to check (Phase 4). |
| Process `VmRSS` (`RssAnon` 333 + `RssFile` 21) | 353 MB | **Below 381** (461 − OS row 60 − margin 20) ✓ |
| `docker stats` | 425 MiB | Not used. It counts the cgroup's active page cache (anon 339 MiB + active file cache 89 MiB, mostly the 176 MB `app.jar` read at boot), and the cgroup's total sits at its 461 MiB limit because page cache fills whatever room it gets. The plan's criterion named this figure; by owner decision on 2026-12-01 the row was judged on the process's own resident memory, which is what the budget rows count. |
