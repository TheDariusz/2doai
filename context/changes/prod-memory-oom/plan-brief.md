# Production Memory Budget and Pressure Recovery (DEV-65) — Plan Brief

> Full plan: `context/changes/prod-memory-oom/plan.md`
> Frame brief: `context/changes/prod-memory-oom/frame.md`

## What & Why

> **The actual problem to plan around is**: the JVM's permitted footprint is larger than the 461 MB
> VM it runs in. After boot only ~80 MB is left, so the normal one-time growth that comes from
> using the app (first mail, logins, heap commits) exhausts the machine within hours to days, whether
> or not anything leaks.

We bound the footprint with fixed caps sized from measurement, make memory visible, and add a
recovery path that reacts to kernel memory pressure — because the JVM never throws
`OutOfMemoryError` in this failure, and nothing restarts a frozen machine today.

## Starting Point

The entire memory budget is `-XX:MaxRAMPercentage=70` in `backend/Dockerfile:17`; `fly.toml` has no
swap; Fly restarts only on a non-zero process exit. The prod image has no `jcmd`, so the snapshot
procedure from the frame cannot run as written. A 5-minute `event=heartbeat` line already reaches
Loki.

## Desired End State

Worst-case JVM footprint plus the OS share is below 461 MB by construction, and the heap is claimed
at boot — a machine that boots is a machine that fits. Every heartbeat carries memory figures by
pool. If available memory still collapses, the app exits within about two minutes and Fly restarts
it; the owner is alerted to that and, earlier, to shrinking headroom.

## Key Decisions Made

| Decision | Choice | Why (1 sentence) | Source |
| --- | --- | --- | --- |
| Problem to solve | Overcommitted budget, not a leak hunt | 30 days of Fly metrics and the v35 recurrence explain the outage without a leak. | Frame |
| Fail-fast mechanism | Act on kernel pressure, not Java OOM | The heap never reaches its cap, so `ExitOnOutOfMemoryError` alone would not fire. | Frame |
| Where headroom comes from | Fixed caps on the 512 MB machine | A 1–10 user app does not need a 320 MB heap, and it costs nothing. | Plan |
| Machine size after the gate | Stay on 512 MB; 1 GB rejected (2026-12-01) | Measured pools sum to 445 of 461 MB; the gap was the rule's multipliers, not the app. | Owner |
| Budget rule on 512 MB | Measured peak × 1.1 per pool, 20 MB margin; ceilings as flags, not budget | Strict ×1.25–1.5 + 40 MB left no heap; swap and the watchdog take the spikes. | Plan (amended) |
| Final heap | `-Xms`=`-Xmx`=96m, pre-touched | Live set peaks at 45 MB (47 %); frees ~17 MB vs Deploy 1. | Plan (amended) |
| Untracked native (54 MB, growing) | `MALLOC_ARENA_MAX=2`, then re-measure | The only row that does not fit; must come in ≤ 39 MB. | Plan (amended) |
| JIT / code cache | Ceiling only (48 MB), JIT unchanged | No performance cost; a full cache only stops compiling. | Owner |
| NMT | On until Phase 7 closes | Only split of native memory; needed to watch the untracked row. | Owner |
| Recovery | Swap + in-app pressure watchdog | Self-heals in a minute; the 21.11 outage lasted four days with an alert already in place. | Plan |
| Measurement | Memory fields on the heartbeat + hourly NMT line | No `jcmd` in the image; this gives a permanent curve and feeds alerts. | Plan |
| Rollout | Stopgap + telemetry first, measured caps second | Stops the bleeding now; every final number is measured. | Plan |
| Alerting | Low-memory and watchdog-restart rules in `thedariusz-ops` | A machine that silently self-heals would hide a wrong budget. | Plan |
| Provisional cap | Heap only (`-Xmx160m`) | An unmeasured metaspace cap risks a boot loop; a small heap fails loudly. | Plan |
| Final heap shape | `-Xms` = `-Xmx` with pre-touch | Footprint is flat from boot instead of growing for days. | Plan |
| If 512 MB does not fit | Stop at a gate for the owner's 1 GB decision | A cost change is the owner's call under `infrastructure.md`. Taken on 2026-12-01: rejected. | Plan |
| If a leak shows up | New change; caps and watchdog still ship | The caps bound the damage either way. | Plan |

## Scope

**In scope:**
- Memory probe (JVM MXBeans + Linux `/proc`), heartbeat memory fields, hourly NMT summary line
- JVM flags in the Dockerfile, swap and watchdog switch in `fly.toml`, Tomcat thread cap
- Pressure watchdog with boot grace and kill switch
- Declared Fly restart policy, console key-value pairs, CI guard on the flags; two alert rules and the contract update in `thedariusz-ops`
- `docs/index.html` walk, `infrastructure.md`, runbook section
- 7-day verification

**Out of scope:**
- Fixing a leak, should one be found
- 1 GB machine (unless the measurement gate requires it)
- JDK image / `jcmd`, heap dumps, GC change, Actuator metrics endpoints
- Session model, frontend

## Architecture / Approach

A `MemoryProbe` port in `observability` with two adapters (JVM MXBeans, `/proc`) feeds both the
`Heartbeat` and a `MemoryWatchdog`. The heartbeat logs the snapshot as top-level JSON keys to Loki;
`NativeMemoryReport` adds the per-category native split hourly through the `DiagnosticCommand`
MBean. The watchdog runs on its own daemon thread, and after sustained low `MemAvailable` under real PSI pressure logs
`memory_watchdog_restart`, flushes logging with a bounded wait, and halts with exit code 70 (3 is taken by `ExitOnOutOfMemoryError`) — which
Fly's `on-failure` policy turns into a restart. Grafana rules in the ops repo read the same fields.

## Phases at a Glance

| Phase | What it delivers | Key risk |
| --- | --- | --- |
| 1. Telemetry and stopgap (deploy 1) | Heartbeat memory fields, NMT line, `-Xmx160m`, swap, declared restart policy, console `%kvp`, CI guard | 160 MB heap too small → Java OOM and restarts (loud, recoverable) |
| 2. Measure and decide | Budget table, leak verdict, gate | Soak too quiet to show peak use (no mail, no logins) |
| 3. Fitted budget and watchdog (deploy 2) | 96 MB pre-touched heap, ceilings, `MALLOC_ARENA_MAX=2`, Tomcat 20, watchdog (floor 20) | A ceiling set too low loops at boot; a wrong floor restarts needlessly |
| 4. Re-measure on deploy 2 | Budget recomputed from real numbers; gate *Fits* / *Does not fit* | Arena cap recovers less than 15 MB → owner picks a correction lever |
| 5. Alerts in thedariusz-ops | Low-memory (< 30 MB) and restart rules, contract update | Second repo, needs the owner's `tofu apply` |
| 6. Documentation | Architecture page walk, infra record (512 MB decision), runbook | Partial walk that reads like a complete one |
| 7. Seven-day verification | Evidence that the end state holds; DEV-65 closed | A failed check restarts the 7-day clock |

**Prerequisites:** `fly` CLI authenticated; grafana MCP reachable; local Docker and the dev Postgres from `compose.yaml`; OpenTofu env for the ops repo.
**Estimated effort:** ~4 working sessions (Phase 1 — done; Phases 3 + 6; Phase 4; Phase 5), spread over ~10 calendar days from Deploy 2 because of its soak and the 7-day window (the soak sits inside the window).

## Open Risks & Assumptions

- Frame confidence is MEDIUM: a leak is not ruled out until Phase 2's data is in. The plan does not assume the outcome.
- 512 MB did not fit the original rule (heap −56 MB); 1 GB was rejected, so the plan now rests on a 20 MB margin plus swap and the watchdog. If `MALLOC_ARENA_MAX=2` does not bring untracked native under 39 MB, Phase 4 stops for a correction lever.
- Untracked native grew 24 → 54 MB in the first soak; it may be arena fragmentation (bounded) or a native leak. The extended leak rule watches it in Phases 4 and 7.
- The soak must include real activity (a mail, a login) or peak figures will be understated — Phase 3 re-checks the first-mail drop.
- The watchdog floor (20) and the low-memory alert (30) are derived from the budget, not from a reading taken after the heap was pre-touched; Phase 4's numbers may move them.
- Under a severe stall the watchdog thread itself may be slow to run; swap and the budget are the first two lines of defence, the watchdog the third.
- `heap_live_mb` is heap used right after a full GC the hourly report forces (SerialGC's tenured
  collection usage would otherwise stay frozen between rare full GCs); no class histogram is
  available without `jcmd`.
- The recovery path depends on Fly's `on-failure` restart policy, now declared in `fly.toml`;
  whether Fly resets its 10-retry count after a healthy run is unverified.
- The 7-day proof needs one uninterrupted boot, so backend deploys are frozen for that week.

## Success Criteria (Summary)

- Seven days with no OOM kill, no synthetic-probe gap and no watchdog restart.
- Available memory stays above 30 MB (watchdog floor + 10) all week, visible on the heartbeat curve.
- The leak question has a recorded answer, and the owner hears about low memory before users do.
