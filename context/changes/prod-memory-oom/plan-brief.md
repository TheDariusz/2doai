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
| Recovery | Swap + in-app pressure watchdog | Self-heals in a minute; the 21.11 outage lasted four days with an alert already in place. | Plan |
| Measurement | Memory fields on the heartbeat + hourly NMT line | No `jcmd` in the image; this gives a permanent curve and feeds alerts. | Plan |
| Rollout | Stopgap + telemetry first, measured caps second | Stops the bleeding now; every final number is measured. | Plan |
| Alerting | Low-memory and watchdog-restart rules in `thedariusz-ops` | A machine that silently self-heals would hide a wrong budget. | Plan |
| Provisional cap | Heap only (`-Xmx160m`) | An unmeasured metaspace cap risks a boot loop; a small heap fails loudly. | Plan |
| Final heap shape | `-Xms` = `-Xmx` with pre-touch | Footprint is flat from boot instead of growing for days. | Plan |
| If 512 MB does not fit | Stop at a gate for the owner's 1 GB decision | A cost change is the owner's call under `infrastructure.md`. | Plan |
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
| 3. Final budget and watchdog (deploy 2) | Caps for every pool, heap claimed at boot, watchdog | A cap set too low loops at boot; a wrong floor restarts needlessly |
| 4. Alerts in thedariusz-ops | Low-memory and restart rules, contract update | Second repo, needs the owner's `tofu apply` |
| 5. Documentation | Architecture page walk, infra record, runbook | Partial walk that reads like a complete one |
| 6. Seven-day verification | Evidence that the end state holds; DEV-65 closed | A failed check restarts the 7-day clock |

**Prerequisites:** `fly` CLI authenticated; grafana MCP reachable; local Docker and the dev Postgres from `compose.yaml`; OpenTofu env for the ops repo.
**Estimated effort:** ~3 working sessions (Phase 1; Phases 3 + 5; Phase 4), spread over ~10 calendar days because of the 24–48 h soak and the 7-day window.

## Open Risks & Assumptions

- Frame confidence is MEDIUM: a leak is not ruled out until Phase 2's data is in. The plan does not assume the outcome.
- 512 MB may not fit a ≥ 128 MB heap once non-heap is measured; the gate then asks for 1 GB.
- The soak must include real activity (a mail, a login) or peak figures will be understated — Phase 3 re-checks the first-mail drop.
- Under a severe stall the watchdog thread itself may be slow to run; swap and the budget are the first two lines of defence, the watchdog the third.
- `heap_live_mb` is heap used right after a full GC the hourly report forces (SerialGC's tenured
  collection usage would otherwise stay frozen between rare full GCs); no class histogram is
  available without `jcmd`.
- The recovery path depends on Fly's `on-failure` restart policy, now declared in `fly.toml`;
  whether Fly resets its 10-retry count after a healthy run is unverified.
- The 7-day proof needs one uninterrupted boot, so backend deploys are frozen for that week.

## Success Criteria (Summary)

- Seven days with no OOM kill, no synthetic-probe gap and no watchdog restart.
- Available memory stays above twice the watchdog floor all week, visible on the heartbeat curve.
- The leak question has a recorded answer, and the owner hears about low memory before users do.
