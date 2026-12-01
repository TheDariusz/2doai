# Production Memory Budget and Pressure Recovery (DEV-65) Implementation Plan

## Overview

The prod JVM is allowed a larger footprint than the 461 MB Fly machine it runs in, so ordinary
one-time growth exhausts the machine within hours to days. This plan bounds the footprint with
a budget sized from measured numbers, puts a memory curve on the existing heartbeat, and adds a
recovery path that acts on kernel memory pressure. It ships in two production deploys: a stopgap
with telemetry first, the measured budget and a watchdog second, each followed by a measurement
soak. The machine stays at 512 MB (owner decision, 2026-12-01).

## Current State Analysis

Problem framing is settled in `frame.md` (confidence MEDIUM) and is not re-opened here.

| Hypothesis (from the frame) | Verdict |
| --- | --- |
| Anonymous sessions accumulate in the heap | NONE |
| Scheduler / cache leak, incl. the DEV-63 reminder scheduler | NONE from code; not yet proven at runtime |
| Loki appender queue grows | NONE as cause; a symptom of the stall |
| Memory budget overcommitted | STRONG |

Narrowing signals carried over: MemTotal is 461 MB; only ~80–85 MB is available right after every
boot; available memory falls in steps tied to first use of a code path (first e-mail: 41 → 18 MB);
the machine sits at ≤ 10 MB for hours before each death; v35 showed the same on 19–21.11, so this is
not new with DEV-63. The heap cap (70 % ≈ 320 MB) is never reached, so the JVM never throws
`OutOfMemoryError` — the kernel stalls the process first.

What the deploy config adds to that picture:

- The whole memory budget is one flag, `-XX:MaxRAMPercentage=70` (`backend/Dockerfile:17`). Nothing
  caps metaspace, code cache, direct memory or thread count. NMT is off.
- `backend/fly.toml` has no `swap_size_mb` and no `[[restart]]` section. The live machine's
  restart policy is `on-failure`, 10 retries: it restarts on a non-zero process exit and on nothing
  else. That policy is live state only — nothing in the repo declares or guards it. The HTTP check
  (`fly.toml:28-37`) only routes traffic.
- The machine has one vCPU, so the JVM runs SerialGC. Its tenured pool is managed only by the full
  collector, so `MemoryPoolMXBean.getCollectionUsage()` on it changes only after a full GC — zero
  before the first, frozen in between. At this load a soak can pass with no full GC at all.
- The runtime image `eclipse-temurin:25-jre` contains `java jfr jrunscript jwebserver keytool
  rmiregistry` — **no `jcmd`**. The frame's snapshot procedure cannot run as written. The image does
  contain `java.management` and `jdk.management`, so the same figures are readable in-process.
- `observability/Heartbeat.java:25-28` logs `event=heartbeat` every 5 minutes on Boot's single
  scheduler thread; the `2doai-silent` rule in `thedariusz-ops` alerts on its absence.
  `HeartbeatTest` pins "exactly one key-value pair".
- `repo-checks.yml:43-49` already asserts in CI that `fly.toml` declares `[[vm]] memory`.

## Desired End State

The JVM's measured footprint — heap, metaspace, code cache, direct memory, thread stacks, the
JVM's own native use, untracked native (glibc) — plus the OS share and the JVM's file working set,
each with a 10 % allowance, plus a 20 MB margin, is below 461 MB, re-measured after the deploy that
sets it (revised rule, Phase 2 amendment). The heap is a fixed 96 MB claimed at boot; metaspace,
code cache and direct memory have hard ceilings above their budget rows. Spikes beyond the budget
fall to swap, and a real collapse to the watchdog. Every heartbeat line in Loki carries the
memory figures, split by pool. If available memory still collapses, the app exits on its own within
about two minutes (four under the Phase 2 *No PSI* fallback) and Fly restarts it; the owner gets an alert for that and an earlier one for
shrinking headroom. The leak question has a recorded answer from data.

Verified by: seven consecutive days with no `oom_killed` event, no synthetic-probe gap, no watchdog
restart, and minimum available memory above the alert floor (Phase 7 checks).

### Key Discoveries:

- No `jcmd` in the prod image; `jdk.management` is present (checked with
  `java --list-modules` in `eclipse-temurin:25-jre`), so NMT is readable through the
  `com.sun.management:type=DiagnosticCommand` MBean (`vmNativeMemory`).
- `swap_size_mb` is a **top-level** `fly.toml` key, not a `[[vm]]` field (Fly configuration
  reference).
- Fly restarts only on non-zero exit, at most 10 times. A watchdog that fires right after boot
  would spend all 10 and leave the machine down. **Unverified:** whether Fly resets that count after
  a healthy run. Until it is known, treat every self-heal exit as spending one retry for good — the
  `2doai-memory-restart` alert (Phase 5) makes each one visible, and the runbook says how to reset
  the machine.
- loki4j sends in 5-second batches (`logback-loki.xml`), so a line logged immediately before a
  halt is lost unless the logger is flushed.
- `-XX:+ExitOnOutOfMemoryError` does not fire in the observed failure (frame). It is still worth
  having: with a deliberately small fixed heap, a Java `OutOfMemoryError` becomes possible for the
  first time, and it must restart the app instead of leaving it half-alive. It acts only on
  VM-raised OOMs (heap, metaspace, thread creation); a "Direct buffer memory" OOM is thrown from
  `java.nio.Bits` and does not trigger it — hence the generous direct-memory cap (Phase 2).
- Alert rules are OpenTofu in `../thedariusz-ops/grafana/alerts_logs.tf` (chain A instant query →
  B reduce → C threshold); the event vocabulary is §7.2 of
  `../thedariusz-ops/docs/superpowers/specs/2026-11-05-central-logging-alerting-design.md`.

## What We're NOT Doing

- **Not fixing a leak.** If Phase 2 finds one, this plan stops at its gate and the leak becomes a
  new change (start with `/10x-frame`). The budget and watchdog still ship.
- **Not scaling to 1 GB.** The Phase 2 gate said the original rules cannot fit 512 MB; the owner
  rejected 1 GB on 2026-12-01 and the budget rule was revised instead (Phase 2 amendment). 1 GB
  stays the documented escalation (Phase 6 runbook).
- Not switching the JIT to C1-only and not changing `-Xss` (owner decision, 2026-12-01).
- Not turning NMT off in this change; it stays until Phase 7 closes (follow-up issue).
- Not switching to a JDK runtime image and not adding `jcmd`.
- Not writing heap dumps on OOM — the machine has no volume to hold one.
- Not changing the garbage collector, the session model or the 30-day session timeout.
- Not exposing Actuator `metrics` / `prometheus` endpoints, and not adding Micrometer.
- Not making the Fly HTTP check restart machines, and not adding a scheduled preventive restart.
- Not touching the frontend.

## Implementation Approach

Deploy 1 changes only what is safe without measurement: the heap ceiling drops to a fixed 160 MB
(a too-small heap fails loudly and restarts; an unmeasured metaspace cap could loop at boot), swap
turns a hard stall into slowness, and the heartbeat starts reporting memory. After 24–48 h the data
gives real non-heap figures. Deploy 2 fixes the heap at 96 MB with pre-touch so the footprint is
flat from boot, caps glibc arenas (the row that did not fit), puts ceilings on metaspace, code cache
and direct memory, and adds the watchdog. A second soak (Phase 4) proves the revised budget fits
before the 7-day window counts.

The two deploys are two PRs. Phase 1 goes out on the Linear branch
(`thedariusz/dev-65-backend-na-produkcji-puchnie-w-pamieci-i`). Phases 3 and 5 go on
`thedariusz/dev-65-deploy-2`, cut from `master` right after the Phase 1 merge; `measurements.md` is its
first commit (1.8, 1.9 and the Phase 1 Implementation Note already write to it). DEV-65 stays **In Progress** between them and moves to **In Review** with the second PR. The
Phase 4 and Phase 7 results land in a third, docs-only PR (the deploy job's `changes` step skips it, so the JVM
keeps running); DEV-65 closes when it merges. Phase 5's PR is in `thedariusz-ops`.

Memory reading sits behind a port in `observability`, with one adapter for the JVM's MXBeans and one
for Linux `/proc`. Heartbeat and watchdog depend on the port, so both are testable without a Linux
box and inert where `/proc` is absent (macOS dev, any non-Linux CI).

All new identifiers, log messages and test names are English; nothing here is user-facing copy.

## Critical Implementation Details

**Timing & lifecycle.** The watchdog must run on its own daemon thread, not on Boot's shared
scheduler thread: that thread is exactly what stops ticking during a stall, and a long proposal fire
can hold it for a model call plus SMTP. It must not evaluate during a boot grace period (10 min),
or a floor breached at startup burns Fly's 10 restart retries and leaves the machine down for good.

**State sequencing on exit.** The obvious order — log, then exit — loses the log line: loki4j holds
it for up to 5 s, and `System.exit` runs shutdown hooks that can hang on a stalled machine. The
order is: log the `memory_watchdog_restart` event at `error`; sleep 7 s, so loki4j's 5 s batch
timer fires and its push goes out (stopping the context alone is not enough — loki4j's drain-on-stop
can close its HTTP client before a queued request is sent, the race `LokiLogLineTest.java:152-155`
documents); then stop the Logback `LoggerContext` from a helper thread with a bounded wait (3 s);
then `Runtime.halt(70)` whether or not the flush returned. Exit code **70**, not 3: HotSpot's
`-XX:+ExitOnOutOfMemoryError` already exits with 3, and the two causes must be told apart in Fly's
exit events. The console copy of the line reaches `fly logs` regardless, and since Phase 1 the
console pattern carries key-value pairs, so it includes the figures.

**Debug & observability.** `heap_live_mb` is heap used immediately after a full GC that the hourly
report forces itself (`ManagementFactory.getMemoryMXBean().gc()`). It is the leak signal. It is
*not* the sum of the pools' `getCollectionUsage()`: under SerialGC the tenured figure moves only on
a full GC, which may never happen at this load (Current State). The forced collection pauses the app
for roughly 100 ms once an hour on a 160 MB heap. That is acceptable, and it is the frame's own
measurement without `jcmd`. Read its trend across hours, not one sample.

## Phase 1: Telemetry and Stopgap (Deploy 1)

### Overview

Make memory visible on the heartbeat, cap the heap at a fixed provisional size, add swap, and guard
the new settings in CI. Merging to `master` deploys it.

### Changes Required:

#### 1. Memory snapshot port and adapters

**File**: `backend/src/main/java/com/thedariusz/todoai/observability/` — new `MemorySnapshot`
(record), `MemoryProbe` (port), `JvmMemoryProbe`, `ProcMemoryProbe` (adapters), plus tests beside
`HeartbeatTest`.

**Intent**: One place that answers "how much memory is the JVM and the machine using", so heartbeat
and watchdog do not each parse MXBeans and `/proc`. Write the failing tests first.

**Contract**: `MemorySnapshot` carries, in whole megabytes unless noted: `heapUsed`,
`heapCommitted`, `nonHeapCommitted`,
`metaspaceUsed`, `codeCacheUsed`, `direct` (direct + mapped buffer pools), `threads` (count), and
the OS figures `rss`, `rssAnon`, `rssFile`, `vmSwap` (`VmRSS`, `RssAnon`, `RssFile`, `VmSwap`
from `/proc/self/status`), `memAvailable` and `swapUsed`
(`/proc/meminfo`), `psiFullAvg60` (`/proc/pressure/memory`, percent). OS figures are optional:
absent files yield empty values, never an exception. `ProcMemoryProbe` takes the `/proc` root as a
constructor argument so tests point it at fixture files.

#### 2. Heartbeat carries the memory fields

**File**: `backend/src/main/java/com/thedariusz/todoai/observability/Heartbeat.java`,
`HeartbeatTest.java`

**Intent**: Put the snapshot on the line that already reaches Loki every 5 minutes, so the memory
curve needs no shell access and no new endpoint.

**Contract**: `event=heartbeat` and the message `heartbeat` are unchanged (the `2doai-silent` rule
keys on them). New top-level keys, `snake_case`, integers: `heap_used_mb`, `heap_committed_mb`,
`nonheap_committed_mb`, `metaspace_used_mb`, `code_cache_used_mb`, `direct_mb`,
`threads`, `rss_mb`, `rss_anon_mb`, `rss_file_mb`, `mem_available_mb`, `swap_used_mb`, and
`psi_full_avg60` (decimal). A key
whose value is unavailable is omitted, not sent as zero. A probe failure must never cost the beat:
the heartbeat still logs with whatever was read. `HeartbeatTest`'s "single key-value" assertion
becomes "contains `event=heartbeat` plus the memory keys".

#### 2a. Console lines carry key-value pairs

**File**: `backend/src/main/resources/logback-spring.xml`, `LoggingProfileTest.java`

**Intent**: Boot's default console pattern ends in `%m%n` with no key-value pairs, so `docker logs`
and `fly logs` (the raw fallback when Loki is unreachable) show `heartbeat` without a single figure.
The local container checks (1.6, 3.6) and anyone reading `fly logs` during an incident need them.

**Contract**: Set `CONSOLE_LOG_PATTERN` before the `console-appender.xml` include to Boot's default
pattern with ` %kvp` inserted before `%n`. No `logging.*` key in `application.properties` (the file's
header rule). A `LoggingProfileTest` case asserts a console line with a key-value pair renders it.
Every console line gains its pairs — harmless, since none carries a secret (the Loki line already
publishes the same pairs).

#### 3. Hourly NMT summary and live-heap line

**File**: `backend/src/main/java/com/thedariusz/todoai/observability/NativeMemoryReport.java` (new),
test beside it

**Intent**: Split non-heap memory by JVM category, which MXBeans cannot do, so Phase 2 can size
each cap and see native growth. Measure live heap the only way that is accurate under SerialGC.

**Contract**: Once an hour: force a full GC and read heap used right after it (`heap_live_mb`, see
Critical Implementation Details); then invoke `vmNativeMemory` with `summary` on the
`com.sun.management:type=DiagnosticCommand` MBean. Log one `info` line with `event=nmt_summary`,
`heap_live_mb`, `rss_anon_mb`, `vm_swap_mb` (`VmSwap` from `/proc/self/status`, via `MemoryProbe`),
`nmt_total_committed_mb`, and one `nmt_<category>_mb` key per category (category
name lower-cased, non-alphanumerics to `_`). When NMT is off the MBean answers "Native memory
tracking is not enabled": the line still goes out with `heap_live_mb` and no `nmt_*` keys, and
nothing fails. The parser is tested against a captured summary string. The GC call sits behind the
same kind of small injected seam as the watchdog's exit, so the unit test does not collect for real.

#### 4. JVM flags — provisional

**File**: `backend/Dockerfile`

**Intent**: Remove 160 MB of permitted heap growth today, make a Java OOM restart the app, and turn
NMT on. Non-heap pools stay uncapped until measured.

**Contract**: `ENTRYPOINT` replaces `-XX:MaxRAMPercentage=70` with `-Xmx160m`,
`-XX:+ExitOnOutOfMemoryError`, `-XX:NativeMemoryTracking=summary`. The comment above it states that
the value is provisional and points at this change.

#### 5. Swap

**File**: `backend/fly.toml`

**Intent**: Let memory pressure degrade into slowness instead of a freeze while the budget is still
provisional.

**Contract**: Top-level `swap_size_mb = 512`, with a comment in the file's existing style saying it
is a buffer, not capacity.

#### 5a. Restart policy, declared

**File**: `backend/fly.toml`

**Intent**: Every self-heal in this plan is a non-zero exit that Fly turns into a restart. That
policy must be in the file, not only on the live machine, for the same reason `[[vm]] memory` is.

**Contract**: A `[[restart]]` section with `policy = "on-failure"`, `retries = 10`,
`processes = ["app"]` (the live values), commented as load-bearing for the watchdog and for
`ExitOnOutOfMemoryError`.

#### 6. CI guard

**File**: `.github/workflows/repo-checks.yml`

**Intent**: The same protection `[[vm]] memory` already has: a later "simplification" must not
silently drop the heap cap, the swap or the restart policy.

**Contract**: Three assertions next to the existing one — `backend/fly.toml` declares a top-level
`swap_size_mb`; `backend/fly.toml` has a `[[restart]]` section with `policy = "on-failure"`;
`backend/Dockerfile`'s `ENTRYPOINT` contains `-Xmx` and `-XX:+ExitOnOutOfMemoryError`. The job is
unfiltered (runs on every PR), so no path filter needs changing.

#### 7. Docs touched by this diff

**File**: `docs/index.html`

**Intent**: Keep the page true for what this PR merges; the full walk is Phase 6.

**Contract**: The `Heartbeat` term, the `observability` `<h3>` prose and its class diagram say the
beat carries memory fields and name the new classes. Use only Mermaid constructs already in the
file.

### Success Criteria:

#### Automated Verification:

- Backend tests pass: `cd backend && mvn test`
- New observability tests pass alone: `cd backend && mvn test -Dtest='MemorySnapshot*,ProcMemoryProbe*,JvmMemoryProbe*,HeartbeatTest,NativeMemoryReport*'`
- Docs structure test passes: `node --test docs/index.test.mjs`
- CI guard holds locally: run the four `repo-checks.yml` assertions' shell snippets against the working tree; each exits 0, and the swap one exits 1 after temporarily removing `swap_size_mb`, the restart one after removing `[[restart]]` (restore afterwards)
- Image carries the flags: `docker build -t 2doai-mem backend && docker inspect --format '{{json .Config.Entrypoint}}' 2doai-mem` prints an array containing `-Xmx160m`, `-XX:+ExitOnOutOfMemoryError`, `-XX:NativeMemoryTracking=summary`
- The image runs under the provisional heap: with the dev Postgres from `backend/compose.yaml` up, `docker run -d --memory=461m --memory-swap=461m` the image with the dev datasource pointed at `host.docker.internal`; within 90 s `GET /actuator/health/liveness` answers `{"status":"UP"}`; the boot `event=heartbeat` line in `docker logs` shows `heap_committed_mb` ≤ 160; after 20 requests each to `GET /api/ping` and `GET /api/categories` (the second answers 401 through the full security chain), the container is still running and `docker logs` holds no `OutOfMemoryError`. Mail and AI paths need real credentials and are covered by the prod soak, not here
- Deploy is live with swap: after the merge, `fly machine list -a 2doai --json | jq '.[0].config.guest'` shows `memory_mb: 512`, `jq '.[0].config.restart'` shows policy `on-failure`, and the Fly Prometheus query `fly_instance_memory_swap_total{app="2doai"}` returns a value > 0
- Heartbeat carries memory in prod: Loki query `{service="2doai", env="prod"} |= "heartbeat" | json | event="heartbeat"` (grafana MCP) over the last 15 min returns a line with numeric `rss_mb`, `mem_available_mb` and `heap_committed_mb` ≤ 160, and either a numeric `psi_full_avg60` or a note in `measurements.md` that the Fly kernel exposes no PSI (the Phase 2 *No PSI* gate then applies)
- Hourly line arrives: within 65 min of boot the same stream holds one `event="nmt_summary"` line with `heap_live_mb` > 0 and `nmt_total_committed_mb` > 0

#### Manual Verification:

- None.

**Implementation Note**: This phase has no manual gate. Once the automated checks pass, record the
deploy time in `measurements.md` (Phase 2) and wait for the soak window before Phase 2. If the soak
shows a Java OOM exit (`Terminating due to java.lang.OutOfMemoryError` in Loki or `fly logs`), raise
the provisional cap to `-Xmx224m`, redeploy, and restart the soak window: 224 MB still leaves room
under the old 320 MB ceiling, and each OOM exit spends a Fly restart retry.

---

## Phase 2: Measure and Decide

### Overview

Read 24–48 h of telemetry, derive the budget, answer the leak question, and take the fit gate
(Fits / Does not fit) plus any orthogonal gates that apply. No production change.

### Changes Required:

#### 1. Measurement record

**File**: `context/changes/prod-memory-oom/measurements.md` (new)

**Intent**: The numbers every Phase 3 value comes from, written down once so the caps are
traceable and the leak verdict is on record.

**Contract**: Sections: soak window (deploy time, end time, restarts in between); peak and
steady-state value per heartbeat field; NMT committed per category at hour 1 and at the end;
the budget table below; the leak verdict with the two series it rests on; the gate taken.

Budget table — one row per pool, columns *measured peak*, *cap*, *rule*:

| Pool | Cap rule |
| --- | --- |
| OS + Fly init | `MemTotal − rss_anon_mb − mem_available_mb` at steady state, rounded up to 10 MB (`rss_anon`, not `rss`: file pages are also counted inside `MemAvailable`) |
| JVM file working set (mapped `lib/modules`, CDS, jars) | peak `rss_file_mb` × 1.25 — the pages whose reclaim froze the machine |
| Metaspace | peak NMT `Metaspace` committed (`nmt_metaspace_mb`) × 1.25, rounded up to 8 MB — `-XX:MaxMetaspaceSize` limits committed, not used |
| Code cache | NMT `Code` committed, measured peak × 1.5, rounded up to 8 MB, minimum 32 MB |
| Direct memory | measured peak × 2, minimum 32 MB — generous on purpose: a "Direct buffer memory" OOM is thrown from Java code, so `ExitOnOutOfMemoryError` does not catch it and the app would be left half-alive |
| Thread stacks | NMT `Thread` committed, measured peak × 1.25 |
| Other JVM native | every NMT category not in another row (all except Java Heap, Metaspace, Code, Thread, Shared class space — Class, Compiler, Arena Chunk, GC, Symbol, Internal, Module, Synchronizer, Other, NMT, …), summed at its peak × 1.25 — Compiler and arena spikes on first use of a path are the frame's failure pattern |
| Untracked native (glibc malloc arenas, native libraries) | peak over the hourly `nmt_summary` lines of `rss_anon_mb + vm_swap_mb − (nmt_total_committed_mb − nmt_shared_class_space_mb)` (floor 0; CDS is a file mapping, already in the file-working-set row), × 1.5, rounded up to 8 MB — every term from one line, so one moment; swapped-out pages counted; heap read from the same NMT sample (right after the forced GC committed ≈ resident) |
| Safety margin | 40 MB, fixed |
| **Heap (`-Xmx` = `-Xms`)** | 461 MB minus every row above, rounded down to 8 MB |

If the untracked-native row comes out above 40 MB, Phase 3 also sets `MALLOC_ARENA_MAX = "2"` in
`fly.toml` `[env]` (glibc arena growth is the usual source of that gap on a small machine).

Leak verdict rule: **no leak** when `heap_live_mb` at the end of the window is within 10 % of its
value 6 h after boot, and `nmt_total_committed_mb` minus the heap category moves by less than
10 MB between hour 6 and the end (the same baseline as the heap half, meaningful for any soak ≥ 24 h). Otherwise **leak suspected**, naming the growing series.

Gate:

- **Fits** — computed heap ≥ 128 MB and peak `heap_live_mb` ≤ 60 % of it → Phase 3 with these caps.
- **Does not fit** — otherwise → stop; the owner decides on 1 GB. On 1 GB the same table is
  recomputed with MemTotal ≈ 960 MB and Phase 3 proceeds.
- **No PSI on Fly** (1.8 found no `psi_full_avg60`) — orthogonal to the two above: Phase 3 sets
  `floor-mb` to 15 and `consecutive-samples` to 8 in `fly.toml` `[env]`, so the `MemAvailable`-only
  fallback restarts only on a long, deep collapse, and records that in `measurements.md`.
- **Leak suspected** — Phase 3 proceeds with the caps (they bound the damage); open a new change
  for the leak and link it from `change.md`.

### Success Criteria:

#### Automated Verification:

- Soak window is long enough: the oldest `event="heartbeat"` line carrying `rss_mb` in Loki is ≥ 24 h old
- Data is complete: `sum(count_over_time({service="2doai", env="prod"} |= "heartbeat" | json | event="heartbeat" | rss_mb > 0 [24h]))` returns exactly one series ≥ 250 (288 expected; allows restarts). The outer `sum` is required: `| json` turns every memory field into a label, so without it each line is its own series
- `measurements.md` exists, has all six sections, and every budget row has a number in *measured peak* and *cap*: `grep -c '^| ' context/changes/prod-memory-oom/measurements.md` ≥ 10 and no cell reads `TBD`
- Budget is consistent: every row's *cap* follows from its *measured peak* by the stated rule (recompute each), and the heap row is ≥ 128 MB — the heap is 461 minus the rest by definition, so the real "does it fit" proof is Phase 3's container check and the 7-day window, not this sum. **Amended 2026-12-01:** checked instead against the revised rule — the "Revised budget (512 MB)" section of `measurements.md` (Phase 3 change 0) has every row recomputed from the first soak's peaks, the heap at 96 with peak `heap_live_mb` ≤ 57, and the untracked-native allowance derived; the fit itself is proven by Phase 4
- No stall during the soak: Loki `max(max_over_time({service="2doai", env="prod"} |= "heartbeat" | json | event="heartbeat" | unwrap psi_full_avg60 [24h]))` and Grafana `min_over_time(probe_success{job="2doai"}[24h])` — record both; a probe minimum of 0 is noted in `measurements.md` with its timestamp

#### Manual Verification:

- If the gate is **Does not fit**: the owner approves or rejects scaling to 1 GB (human: a paid-tier change is the owner's decision under `infrastructure.md`'s approval rule)

**Implementation Note**: If the gate is *Fits* or *Leak suspected*, continue to Phase 3 without
waiting. If it is *Does not fit*, pause for the owner's decision.

### Amendment (2026-12-01): revised budget rule for 512 MB

Outcome on record in `measurements.md`: gate *Does not fit* (heap −56 MB); the owner rejected 1 GB.
The unmultiplied pools already sum to 445 of 461 MB — the gap is the rule's multipliers, margin and
128 MB heap floor, not the app. From here on the budget uses this rule:

| Pool | Budget row | Hard ceiling (flag) |
| --- | --- | --- |
| OS + Fly init | measured steady state, rounded up to 10 MB | — |
| JVM file working set | peak `rss_file_mb` (no multiplier — reclaimable, and PSI stayed ≈ 0 at 12 MB) | — |
| Metaspace | peak NMT `Metaspace` × 1.1 | `MaxMetaspaceSize` = peak × 1.25 rounded up to 8 |
| Code cache | peak NMT `Code` × 1.1 | `ReservedCodeCacheSize=48m` |
| Direct memory | measured peak × 1.1 | `MaxDirectMemorySize=32m` |
| Thread stacks | peak NMT `Thread` × 1.1 | Tomcat `threads.max=20` |
| Other JVM native | Σ peaks of the other NMT categories × 1.1 | — |
| Untracked native | peak of the untracked formula × 1.1 | `MALLOC_ARENA_MAX=2` (bounds, not caps) |
| Safety margin | 20 MB, fixed — swap (512 MB) and the watchdog absorb what it does not | — |
| Heap | **96 MB fixed** (`-Xms` = `-Xmx`, pre-touched); peak `heap_live_mb` ≤ 60 % of it | `-Xmx96m` |

Every budget row rounds up to a whole MB. **Fits** when the rows sum to ≤ 461 MB. Applied to the
first soak, every row except untracked native sums to 418 MB, so untracked native fits at a
measured peak ≤ 39 MB (it was 54 MB) — that is what Phase 4 checks after the arena cap.

Extended leak rule (Phases 4 and 7): the Phase 2 rule, plus **untracked native** (same formula) moves
by less than 10 MB between hour 6 and the end. It grew 40 → 51 MB in the first soak, which the
original rule could not see.

---

## Phase 3: Fitted Budget and Pressure Watchdog (Deploy 2)

### Overview

Shrink the footprint to the 512 MB budget from the revised rule (Phase 2 amendment): fixed 96 MB
heap claimed at boot, glibc arenas capped, hard ceilings on every capped pool, and the watchdog as
the safety net. One PR on `thedariusz/dev-65-deploy-2`; its fit is proven by Phase 4, not assumed.

### Changes Required:

#### 0. Revised budget on record

**File**: `context/changes/prod-memory-oom/measurements.md`

**Intent**: Every flag value below must trace to a number on record, as before. This closes row 2.4
on the revised rule.

**Contract**: A new section "Revised budget (512 MB)" after §6: the revised table (Phase 2
amendment) computed from the first soak's peaks, the derived untracked-native allowance, and each
flag value with the row it comes from.

#### 1. Final JVM flags

**File**: `backend/Dockerfile`

**Intent**: Make the footprint flat from boot and smaller than Deploy 1's by the heap it never used,
with a hard ceiling on every pool that can be capped.

**Contract**: `ENTRYPOINT` carries `-Xms96m -Xmx96m -XX:+AlwaysPreTouch`,
`-XX:MaxMetaspaceSize=160m`, `-XX:ReservedCodeCacheSize=48m`, `-XX:MaxDirectMemorySize=32m`, and
keeps `-XX:+ExitOnOutOfMemoryError` and `-XX:NativeMemoryTracking=summary` (NMT stays until Phase 7
closes; turning it off is a follow-up). The comment above the line names the "Revised budget"
section of `measurements.md` as the source and says the ceilings are ceilings, not budget rows: the
budget counts measured use. Ceiling values: metaspace = first-soak peak `metaspace_used_mb` 123 (non-class + class space, both capped by the flag) × 1.25 rounded up to 8 = 160 (first written as 106 × 1.25 = 136, corrected in the PR #86 review);
code cache = 48 (peak 33 plus room for first-use compilation, under the 240 MB segmented-cache
threshold, so one non-segmented heap); direct = 32 (measured 0; a "Direct buffer memory" OOM is
thrown from Java code and bypasses `ExitOnOutOfMemoryError`, so it must never be the binding limit).
A full code cache only stops compilation and logs a warning; a metaspace or heap OOM exits with
code 3 and Fly restarts the app. `-Xss` and the JIT mode stay at their defaults (owner decision:
no C1-only).

#### 2. glibc arena cap

**File**: `backend/fly.toml`

**Intent**: Untracked native memory (54 MB peak, still rising) is the row that does not fit. On a
1-vCPU machine glibc still creates up to 8 arenas, one per contending thread, and fragments them.

**Contract**: `[env]` gains `MALLOC_ARENA_MAX = "2"`, commented with the measured gap and a pointer
to `measurements.md`. It applies to the JVM process at start; no code change.

#### 3. Thread cap

**File**: `backend/src/main/resources/application.properties`

**Intent**: Tomcat's default of 200 worker threads lets a burst of requests grow the thread-stack
row past what was measured. An app with 1–10 users needs nowhere near that concurrency.

**Contract**: `server.tomcat.threads.max=20`, with a comment tying it to the memory budget's thread
row. The row is measured (NMT `Thread`); the cap keeps the measurement valid under load.

#### 4. Pressure watchdog

**File**: `backend/src/main/java/com/thedariusz/todoai/observability/MemoryWatchdog.java` (new),
`MemoryWatchdogProperties.java` (new), tests beside them

**Intent**: When available memory stays below a floor under real pressure, exit on purpose so Fly
restarts the app in about a minute instead of the kernel freezing it for half an hour. On a budget
with a 20 MB margin this is the safety net the multipliers used to be. Failing tests first.

**Contract**: Runs on its own single daemon thread (see Critical Implementation Details). Reads
`memAvailable` and `psiFullAvg60` from `MemoryProbe` every `sample-interval`. A reading is a
breach when `memAvailable` is below `floor-mb` **and** `psiFullAvg60` is at or above
`psi-full-threshold` — low `MemAvailable` alone is not pressure once swap exists (idle anonymous
pages paged out leave it low on a healthy machine), and a needless restart spends a Fly retry. When
the PSI file is absent the rule falls back to `memAvailable` alone. After `consecutive-samples`
breaches in a row, and only once `boot-grace` has passed since `ApplicationReadyEvent`, it
logs `event=memory_watchdog_restart` at `error` with `mem_available_mb`, `psi_full_avg60`,
`floor_mb`, `uptime_s`, flushes logging as Critical Implementation Details orders it, and halts with
exit code 70. An absent `memAvailable` (non-Linux) never counts as a breach. Any non-breaching
reading resets the count.

Configuration, bound with Jakarta Bean Validation under `app.memory-watchdog`: `enabled` (default
`false`), `floor-mb` (20), `psi-full-threshold` (10.0), `consecutive-samples` (4), `sample-interval`
(30 s), `boot-grace` (10 min). The default floor is (margin 20 + file-working-set row 21) / 2,
rounded down — derived from the budget, not from a steady-state reading taken before the heap was
pre-touched. The whole flush-and-halt step is one injected seam, `Terminator.terminate(int code)`:
the production implementation sleeps 7 s, stops the `LoggerContext` with its bounded wait and
calls `Runtime.halt`; unit tests use a recording fake, so they neither sleep nor stop the
process-wide `LoggerContext` (which would silence log-capturing tests such as `HeartbeatTest` later
in the same surefire fork). The production implementation is covered by container check 3.6.

#### 5. Enable the watchdog in production only

**File**: `backend/fly.toml`

**Intent**: Dev and tests stay inert; prod gets the watchdog, with a kill switch that needs no code
change.

**Contract**: `[env]` gains `APP_MEMORY_WATCHDOG_ENABLED = "true"`, commented as the kill switch.
The floor stays at its default (20); no override.

#### 6. CI guard and docs touched by this diff

**File**: `.github/workflows/repo-checks.yml`, `docs/index.html`

**Intent**: Guard the final flags; keep the page true for this PR.

**Contract**: The Dockerfile assertion additionally requires `-Xms`, `-XX:MaxMetaspaceSize` and
`-XX:+AlwaysPreTouch`; a new assertion requires `MALLOC_ARENA_MAX` in `backend/fly.toml`.
`docs/index.html`: `MemoryWatchdog` in the `observability` prose and class diagram.

### Success Criteria:

#### Automated Verification:

- Backend tests pass: `cd backend && mvn test`
- Watchdog behaviour is pinned: `cd backend && mvn test -Dtest='MemoryWatchdog*'` covers — halts after N consecutive breaches; one good reading resets; low memory with PSI below the threshold is not a breach; with no PSI file low memory alone is; never during boot grace; never when `memAvailable` is absent; disabled by default; default floor is 20; logs the event before the halt
- Docs structure test passes: `node --test docs/index.test.mjs`
- Image carries the final flags: `docker build -t 2doai-mem backend && docker inspect --format '{{json .Config.Entrypoint}}' 2doai-mem` contains `-Xms96m`, `-Xmx96m`, `-XX:+AlwaysPreTouch`, `-XX:MaxMetaspaceSize=160m` (raised from 136m in the PR #86 review, see measurements.md), `-XX:ReservedCodeCacheSize=48m`, `-XX:MaxDirectMemorySize=32m`, `-XX:+ExitOnOutOfMemoryError`, `-XX:NativeMemoryTracking=summary`, and `grep -c 'MALLOC_ARENA_MAX' backend/fly.toml` is 1; the CI guard snippets exit 0, and the arena one exits 1 with the line removed (restore afterwards)
- The image boots inside the budget: with the dev Postgres from `backend/compose.yaml` up, `docker run --rm -d --memory=461m --memory-swap=461m -e MALLOC_ARENA_MAX=2` the image with the dev datasource environment pointed at `host.docker.internal`; within 90 s `GET /actuator/health/liveness` answers `{"status":"UP"}`, the boot heartbeat shows `heap_committed_mb` = 96, and `docker stats --no-stream` shows usage below 381 MB (461 − OS row 60 − margin 20); the container holds only the JVM, so the OS share is not in its cgroup. If boot to `UP` takes more than 25 s, raise the Fly check's `grace_period` in the same commit (Performance Considerations)
- Watchdog exits non-zero for real: run the same container with `APP_MEMORY_WATCHDOG_ENABLED=true`, `APP_MEMORY_WATCHDOG_FLOOR_MB=100000`, `APP_MEMORY_WATCHDOG_PSI_FULL_THRESHOLD=0` (Docker Desktop's VM has PSI but no real pressure), `APP_MEMORY_WATCHDOG_BOOT_GRACE=5s`, `APP_MEMORY_WATCHDOG_SAMPLE_INTERVAL=1s`; it exits by itself within 60 s, `docker inspect` reports `ExitCode` 70, and `docker logs` holds the `memory_watchdog_restart` line with `mem_available_mb=` and `floor_mb=` pairs (console `%kvp`, Phase 1 §2a). Then repeat with `SPRING_PROFILES_ACTIVE=prod` and `LOKI_PUSH_URL` pointed at a local capture server on the host (any HTTP listener that writes request bodies to a file, e.g. `python3 -m http.server`-style one-liner logging POST bodies): before the container exits, the captured push contains `memory_watchdog_restart` — the line the `2doai-memory-restart` alert depends on survives the halt
- Deploy is healthy: after the merge, `fly machine list -a 2doai --json | jq '.[0].state'` is `"started"`, and 30 min later the lowest `mem_available_mb` on the heartbeat since boot (Loki `min(min_over_time({service="2doai", env="prod"} |= "heartbeat" | json mem_available_mb, event | event="heartbeat" | unwrap mem_available_mb [30m]))`) is above 30 (floor + 10)
- No watchdog restart in the first hour: Loki `count_over_time({service="2doai", env="prod"} |= "memory_watchdog_restart" [1h])` is 0
- First e-mail no longer eats the headroom: trigger one mail (a sign-in code to the owner's verified account through `POST /api/verification-codes` — since DEV-62 a verified account receives one), then read `mem_available_mb` on the next two heartbeats — it stays above 30 (floor + 10). (A fixed drop limit would fail a correct budget: with the heap pre-touched, the first mail's growth is metaspace and code cache, which may legitimately exceed 10 MB inside their ceilings)

#### Manual Verification:

- None.

**Implementation Note**: No manual gate. Order on the second branch: 3.1–3.6 pass locally; then
Phase 6 is written on the same branch (CLAUDE.md: the docs walk is part of the slice and precedes
In Review); then the PR merges and deploys; then 3.7–3.9 run against prod. Record the deploy time
in `measurements.md`: it starts Phase 4's soak and, if Phase 4 passes, Phase 7's 7-day window.
Phase 5 runs inside that window (ops repo, no backend deploy).

---

## Phase 4: Re-measure on Deploy 2

### Overview

Read 24–48 h of telemetry from the Deploy 2 boot and decide whether the revised budget actually
fits, above all whether `MALLOC_ARENA_MAX=2` brought untracked native memory under its allowance. No
production change unless the gate fails.

### Changes Required:

#### 1. Deploy 2 soak record

**File**: `context/changes/prod-memory-oom/measurements.md`

**Intent**: The revised budget recomputed from post-Deploy-2 numbers, next to the projection it
replaces.

**Contract**: A section "Deploy 2 soak" with the same six parts as §1–§6 (window, heartbeat fields,
NMT per category at hour 1, hour 6 and end, budget table on the revised rule, leak verdict on the
extended rule, gate), plus one line comparing untracked native at hour 6 and at the end against
the first soak (24 → 54 MB). The NMT heap category should read 96.

Gate:

- **Fits** — sum of the revised table's rows (with the heap at 96 and untracked at its new peak ×
  1.1) is ≤ 461, and peak `heap_live_mb` ≤ 57 (60 % of 96) → Phase 7's window continues from the
  Deploy 2 boot.
- **Does not fit** — otherwise → stop; the owner picks the correction (candidates, by recovered MB:
  NMT off ≈ 8 MB, C1-only JIT ≈ 10–15 MB, heap 88 MB = 8 MB, a smaller code-cache ceiling). The
  correction is one small deploy; this phase then reruns from its boot, and Phase 7's window
  restarts with it.
- **Leak suspected** (extended rule, Phase 2 amendment) — orthogonal: the budget still ships; open a
  new change for the growing series and link it from `change.md`.

### Success Criteria:

#### Automated Verification:

- Soak window is long enough: the oldest Deploy 2 heartbeat (the first line with `heap_committed_mb` = 96) is ≥ 24 h old and there is no restart after it (one `start` in `fly machine status`)
- Data is complete: `sum(count_over_time({service="2doai", env="prod"} |= "heartbeat" | json rss_mb, event | event="heartbeat" | rss_mb > 0 [24h]))` returns one series ≥ 250
- The Deploy 2 soak section exists with all six parts: `grep -c '^| ' context/changes/prod-memory-oom/measurements.md` grew by ≥ 10 over the first soak's count and no cell reads `TBD`
- The arena cap worked: peak untracked native (`rss_anon_mb + vm_swap_mb − (nmt_total_committed_mb − nmt_shared_class_space_mb)` over the hourly lines) is ≤ 39 MB
- Budget fits: every row of the recomputed table follows the revised rule (recompute each) and the sum is ≤ 461; peak `heap_live_mb` ≤ 57
- No stall during the soak: Loki `max(max_over_time(… unwrap psi_full_avg60 [24h]))` is below 10 and `min_over_time(probe_success{job="2doai"}[24h])` is 1 on both probes

#### Manual Verification:

- If the gate is **Does not fit**: the owner picks the correction lever (human: it trades performance or telemetry for memory, which is the owner's call)

**Implementation Note**: If the gate is *Fits* (with or without *Leak suspected*), continue to
Phases 5 and 7 without waiting. If it is *Does not fit*, pause for the owner.

---

## Phase 5: Alerts in thedariusz-ops

### Overview

Two alert rules on the new fields, and the shared contract updated to name them. Work happens in
`../thedariusz-ops` on a branch cut from its default branch (the checkout is currently on
`feat/resend-delivery-alerts`).

### Changes Required:

#### 1. Alert rules

**File**: `../thedariusz-ops/grafana/alerts_logs.tf`

**Intent**: Warn before a restart, and make every self-heal visible.

**Contract**: Two rules in the `logs` group, same A → B → C chain and label/annotation shape as the
neighbouring rules, summaries in the language the file already uses, `explore_url` =
`local.explore_url_2doai`:

- `2doai-low-memory` — `min(min_over_time({service="2doai", env="prod"} |= "heartbeat" | json mem_available_mb, event | event="heartbeat" | unwrap mem_available_mb [15m]))` below the literal `30` (watchdog floor 20 + 10; with a 20 MB margin, `2 × floor` would sit at steady state and flap — OpenTofu needs a number); `for = "15m"`; `no_data_state = "OK"` (silence is `2doai-silent`'s job); severity `warning`.
- `2doai-memory-restart` — `sum(count_over_time({service="2doai", env="prod"} |= "memory_watchdog_restart" | json | event="memory_watchdog_restart" [10m]))` > 0; `for = "0s"`; severity `critical`.

#### 2. Contract and cookbook

**File**: `../thedariusz-ops/docs/superpowers/specs/2026-11-05-central-logging-alerting-design.md`,
`../thedariusz-ops/docs/querying-logs.md`

**Intent**: The event vocabulary is a cross-repo contract; new events and fields are named where
alert rules look them up.

**Contract**: §7.2 vocabulary gains `nmt_summary` and `memory_watchdog_restart` and notes that
`heartbeat` from 2doai carries memory fields; the alert table gains the two rules. The cookbook
gains a "2doai memory" entry: the unwrap query for a field's curve (with the `| json <fields>`
form — a bare `| json` over a long range exceeds the 500-series limit), and the restart query.

### Success Criteria:

#### Automated Verification:

- Configuration is valid: `cd ../thedariusz-ops/grafana && tofu validate`
- The plan adds exactly the two rules: `source ~/.config/thedariusz-ops/env && tofu plan` reports changes confined to `grafana_rule_group.logs` and names `2doai-low-memory` and `2doai-memory-restart`
- Both queries return data against prod: run each rule's `expr` through the grafana MCP `query_loki_logs`; the low-memory query returns exactly one series with a number above 30 on a healthy machine, the restart query returns 0 or no series
- After apply, both rules exist and are healthy: grafana MCP `alerting_rules_read` lists both in state `Normal`

#### Manual Verification:

- The owner reads the `tofu plan` output and runs `tofu apply` (human: the ops repo requires the owner to see the plan before any apply)
- A test notification from `2doai-memory-restart` reaches Telegram and e-mail (human: delivery is confirmed on the owner's own devices)

**Implementation Note**: Pause after `tofu plan` for the owner's apply.

---

## Phase 6: Documentation

### Overview

Bring every reviewer-facing and operational document in line with what merged.

### Changes Required:

#### 1. Architecture page

**File**: `docs/index.html`

**Intent**: The full nine-surface walk from `CLAUDE.md` → *Living documentation*, in order, not
only the lines Phases 1 and 3 touched.

**Contract**: `#overview` Observability row; `#code-map` `observability` row; `#backend`
`observability` prose and class diagram (probe port, adapters, `NativeMemoryReport`,
`MemoryWatchdog`, heartbeat fields); terms `<dl>` (memory budget, pressure watchdog); `#flows`
(a watchdog-restart flow, built from constructs already in the file); `#roadmap` Observability card
and `#glossary` Heartbeat row; the `#architecture` deployment prose around the Fly box (swap, fixed
96 MB heap and ceilings, glibc arena cap, declared restart policy, watchdog switch); in `#flows`,
the S-05 note's claim that a dead scheduler tick "becomes a Fly restart instead of silence" is
corrected — Fly's HTTP check only routes traffic, and a frozen machine is restarted only by the
watchdog's exit (the same claim in the `ProposalScheduler` javadoc,
`proposal/ProposalScheduler.java:45-50`, is corrected in the same pass); the `Verified against …`
note stamped with DEV-65. `#data` and the endpoint list are checked and left unchanged (no schema,
no endpoint).

#### 2. Infrastructure decision record

**File**: `context/foundation/infrastructure.md`

**Intent**: The risk register still recommends the flag that caused this, and the 512 MB decision
needs to be on record.

**Contract**: The "JVM OOM-killed on 512 MB" row and Devil's-Advocate item 1 replace
`-XX:MaxRAMPercentage=70` with "measured budget, fixed heap, glibc arena cap, swap, pressure
watchdog", linking `measurements.md`, and record the owner's 2026-12-01 decision: stay on 512 MB,
1 GB rejected; 1 GB remains the escalation if a later measurement no longer fits. While in the
file, the stale "Neon free/idle tier" budget wording flagged in `lessons.md` is corrected.

#### 3. Runbook

**File**: `context/foundation/deployment-runbook.md`

**Intent**: Someone on call needs the budget, the signals and the switches in one place.

**Contract**: A new "Memory budget and pressure watchdog" section: the revised budget table (copied
from `measurements.md` with its date), how to read the curve (Loki heartbeat query in the
`| json <fields>` form; Fly's own metrics are not in Grafana Cloud), what `memory_watchdog_restart`
and exit code 70 mean (and that exit code 3 is a Java `OutOfMemoryError` via
`ExitOnOutOfMemoryError`), how to disable the watchdog (`APP_MEMORY_WATCHDOG_ENABLED`), when to
re-measure (any dependency that adds a large library; a `2doai-low-memory` alert), the correction
levers from Phase 4 with their recovered MB, and the 1 GB escalation with the 2026-12-01 decision.

#### 4. Change record

**File**: `context/changes/prod-memory-oom/change.md`

**Intent**: The notes still state the leak premise and a "done when" that the frame overturned.

**Contract**: Notes corrected to the reframed problem and the actual done criterion; link to
`measurements.md` and to the leak change if one was opened.

### Success Criteria:

#### Automated Verification:

- Docs structure test passes: `node --test docs/index.test.mjs`
- No document still presents the percentage flag as current: `grep -rn "MaxRAMPercentage" docs context/foundation backend .github` returns no line outside historical context (archive, lessons, this change folder)
- Every new class is on the page: `for c in MemoryProbe JvmMemoryProbe ProcMemoryProbe NativeMemoryReport MemoryWatchdog; do grep -q "$c" docs/index.html || echo "missing $c"; done` prints nothing
- The drift ledger is stamped: `grep -n "Verified against" docs/index.html` shows DEV-65
- Mermaid still renders: serve `docs/` and load the page with Playwright (the procedure in the project memory note on headless Mermaid verification); the console has no Mermaid parse error and each edited diagram produces an `<svg>`
- Full gate is green: `/check`

#### Manual Verification:

- None.

---

## Phase 7: Seven-Day Verification

### Overview

Prove the end state over seven days from the Deploy 2 boot that passed Phase 4, and close DEV-65.

### Changes Required:

#### 1. Verification record

**File**: `context/changes/prod-memory-oom/measurements.md`

**Intent**: The closing evidence next to the numbers the budget came from.

**Contract**: A "7-day result" section with the window, the figures below, and the final leak
verdict re-evaluated over the full week with the extended rule (Phase 2 amendment).

### Success Criteria:

#### Automated Verification:

- The window is one uninterrupted boot of ≥ 7 d: `fly machine status <id> -a 2doai` shows the last `start` event ≥ 7 d ago and no `exit`/`start` after it, and the backend deploy job (`gh run list --workflow backend.yml --branch master`) has no `deploy` run that executed in the window. The failure appeared after 23 h–6.4 d of *uptime*, so only one boot older than that proves the budget
- No OOM kill: the same event log shows no exit with `oom_killed=true` in the window
- No probe gap: Grafana Prometheus `min_over_time(probe_success{job="2doai"}[7d])` is 1
- No watchdog restart: Loki `count_over_time({service="2doai", env="prod"} |= "memory_watchdog_restart" [7d])` is 0
- Headroom held: Loki `min(min_over_time({service="2doai", env="prod"} |= "heartbeat" | json mem_available_mb, event | event="heartbeat" | unwrap mem_available_mb [7d]))` is above 30 (floor + 10), and `max(max_over_time(… unwrap psi_full_avg60 [7d]))` is below the watchdog's `psi-full-threshold` (10)
- No heartbeat gap: no 15-minute bucket in the window without an `event="heartbeat"` line
- Leak verdict over the week is recorded in `measurements.md` using the extended rule

#### Manual Verification:

- None.

**Implementation Note**: Backend deploys are frozen for the window. Frontend-only and docs-only
merges are fine — the deploy job's `changes` step skips them, so the JVM keeps running. If any check
fails, do not close DEV-65: record the failure in `measurements.md`, return to the Phase 4 gate with
the new data, and restart the 7-day window after the correcting deploy. After DEV-65 closes, turning
NMT off (−8 MB) is a separate follow-up issue.

---

## Testing Strategy

### Unit Tests:

- `ProcMemoryProbe` against fixture `/proc` trees: normal values, missing files, malformed lines, no PSI file.
- `JvmMemoryProbe`: returns non-negative figures; tolerates pools that report no usage.
- `Heartbeat`: event and message unchanged; memory keys present; absent values omitted; a throwing probe still produces the beat.
- `NativeMemoryReport`: parser against a captured summary; the GC seam is called before heap is read; an NMT-disabled answer produces a line with `heap_live_mb` and no `nmt_*` keys.
- `MemoryWatchdog`: the behaviours listed in Phase 3 (3.2), plus exit code 70, driven by a fake probe, a fake clock and a recording exit.
- `MemoryWatchdogProperties`: validation rejects a non-positive floor, sample count or interval.

### Integration Tests:

- Existing `LokiLogLineTest` extended with one heartbeat line, to pin that the memory keys come out as top-level JSON numbers.
- Existing `LoggingProfileTest` / `HealthProbeApiTest` stay green — the watchdog is not a health contributor and must not join the liveness group.
- Container-level checks in Phase 3 (boot inside 461 MB with `MALLOC_ARENA_MAX=2` and the 96 MB heap; forced watchdog exit with code 70, and its line captured by a local Loki stand-in).

### Manual Testing Steps:

1. Owner reads the `tofu plan` and applies it (Phase 5).
2. Owner confirms the test notification on Telegram and e-mail (Phase 5).
3. Owner picks a correction lever only if the Phase 4 gate says *Does not fit* (1 GB was decided on 2026-12-01: rejected).

## Performance Considerations

- NMT `summary` costs a few percent of allocation speed and a few MB; acceptable at this load and it stays on, because it is the only split of native memory available without `jcmd`.
- `-XX:+AlwaysPreTouch` with `-Xms` = `-Xmx` lengthens boot slightly (touching 96 MB). The Fly check's `grace_period` is 30 s; if the Phase 3 container check shows boot beyond ~25 s, raise `grace_period` in the same commit.
- A fixed 96 MB heap means more frequent collections. The ≤ 60 % live-heap rule (live peak 45 MB = 47 %) keeps SerialGC out of back-to-back full collections; a burst beyond it is a Java OOM, which exits (code 3) and restarts.
- `MALLOC_ARENA_MAX=2` can add malloc lock contention under many native-allocating threads; at 1 vCPU and ≤ 20 request threads it is not measurable.
- Swap on a shared-CPU machine is slow. It is a buffer for spikes; sustained `swap_used_mb` growth is a signal the budget is wrong, and the low-memory alert will already be firing.
- The heartbeat adds two small file reads and a few MXBean calls every 5 minutes — nothing touches the database, so Neon's idle window is unaffected (`lessons.md`).

## Migration Notes

- No schema change, no data migration, no API change.
- Each deploy restarts the machine and drops in-memory sessions; users sign in again (accepted trade-off, `auth-session-model.md`).
- Rollback is `fly deploy --image <previous>`; the deploy job logs the prior image. `swap_size_mb` and env changes live in `fly.toml`, so an image-only rollback keeps them — revert the commit if they must go too.
- Watchdog kill switch: set `APP_MEMORY_WATCHDOG_ENABLED = "false"` in `fly.toml` and deploy.

## References

- Frame brief: `context/changes/prod-memory-oom/frame.md`
- Linear DEV-65 — branch `thedariusz/dev-65-backend-na-produkcji-puchnie-w-pamieci-i`
- `backend/Dockerfile:17`, `backend/fly.toml`, `.github/workflows/repo-checks.yml:43-49`, `.github/workflows/backend.yml:143-170`
- `backend/src/main/java/com/thedariusz/todoai/observability/Heartbeat.java:25-28`, `HeartbeatTest.java`, `backend/src/main/resources/logback-loki.xml`
- Health-indicator pattern not to copy here: `reminder/ReminderScheduler.java:51`
- `context/foundation/infrastructure.md:54,86`, `context/foundation/lessons.md` (Neon idleness; "Delivered is not delivered")
- Ops repo: `../thedariusz-ops/grafana/alerts_logs.tf`, `../thedariusz-ops/docs/superpowers/specs/2026-11-05-central-logging-alerting-design.md` §7.2, `../thedariusz-ops/docs/querying-logs.md`
- Fly Prometheus: `https://api.fly.io/prometheus/personal`, metrics `fly_instance_memory_mem_available|mem_total|swap_total{app="2doai"}` (all in bytes); memory pressure is read from the heartbeat's `psi_full_avg60`, not from Fly
- Fly configuration reference (top-level `swap_size_mb`, `[[restart]]` policy): https://fly.io/docs/reference/configuration/

## Progress

> Convention: `- [ ]` pending, `- [x]` done. Append ` — <commit sha>` when a step lands. Do not rename step titles. See `references/progress-format.md`.

### Phase 1: Telemetry and Stopgap (Deploy 1)

#### Automated

- [x] 1.1 Backend tests pass — 1601a90
- [x] 1.2 New observability tests pass alone — 1601a90
- [x] 1.3 Docs structure test passes — 1601a90
- [x] 1.4 CI guard holds locally — 1601a90
- [x] 1.5 Image carries the flags — 1601a90
- [x] 1.6 The image runs under the provisional heap — 1601a90
- [x] 1.7 Deploy is live with swap — 96d21de
- [x] 1.8 Heartbeat carries memory in prod — 96d21de
- [x] 1.9 Hourly line arrives — 96d21de

### Phase 2: Measure and Decide

#### Automated

- [x] 2.1 Soak window is long enough — 96d21de
- [x] 2.2 Data is complete — 96d21de
- [x] 2.3 measurements.md exists with all sections and numbers — 96d21de
- [x] 2.4 Budget is consistent — cff5b3f
- [x] 2.5 No stall during the soak — 96d21de

#### Manual

- [x] 2.6 If the gate is Does not fit: the owner approves or rejects scaling to 1 GB — 96d21de

### Phase 3: Fitted Budget and Pressure Watchdog (Deploy 2)

#### Automated

- [x] 3.1 Backend tests pass — cff5b3f
- [x] 3.2 Watchdog behaviour is pinned — cff5b3f
- [x] 3.3 Docs structure test passes — cff5b3f
- [x] 3.4 Image carries the final flags — cff5b3f
- [x] 3.5 The image boots inside the budget — cff5b3f
- [x] 3.6 Watchdog exits non-zero for real — cff5b3f
- [ ] 3.7 Deploy is healthy
- [ ] 3.8 No watchdog restart in the first hour
- [ ] 3.9 First e-mail no longer eats the headroom

### Phase 4: Re-measure on Deploy 2

#### Automated

- [ ] 4.1 Soak window is long enough
- [ ] 4.2 Data is complete
- [ ] 4.3 The Deploy 2 soak section exists with all six parts
- [ ] 4.4 The arena cap worked
- [ ] 4.5 Budget fits
- [ ] 4.6 No stall during the soak

#### Manual

- [ ] 4.7 If the gate is Does not fit: the owner picks the correction lever

### Phase 5: Alerts in thedariusz-ops

#### Automated

- [ ] 5.1 Configuration is valid
- [ ] 5.2 The plan adds exactly the two rules
- [ ] 5.3 Both queries return data against prod
- [ ] 5.4 After apply, both rules exist and are healthy

#### Manual

- [ ] 5.5 The owner reads the tofu plan output and runs tofu apply
- [ ] 5.6 A test notification from 2doai-memory-restart reaches Telegram and e-mail

### Phase 6: Documentation

#### Automated

- [x] 6.1 Docs structure test passes — b18c865
- [x] 6.2 No document still presents the percentage flag as current — b18c865
- [x] 6.3 Every new class is on the page — b18c865
- [x] 6.4 The drift ledger is stamped — b18c865
- [x] 6.5 Mermaid still renders — b18c865
- [x] 6.6 Full gate is green — b18c865

### Phase 7: Seven-Day Verification

#### Automated

- [ ] 7.1 The window is one uninterrupted boot of ≥ 7 d
- [ ] 7.2 No OOM kill
- [ ] 7.3 No probe gap
- [ ] 7.4 No watchdog restart
- [ ] 7.5 Headroom held
- [ ] 7.6 No heartbeat gap
- [ ] 7.7 Leak verdict over the week is recorded
