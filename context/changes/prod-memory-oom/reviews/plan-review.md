<!-- PLAN-REVIEW-REPORT -->
# Plan Review: Production Memory Budget and Pressure Recovery (DEV-65)

- **Plan**: context/changes/prod-memory-oom/plan.md
- **Mode**: Deep
- **Date**: 2026-11-29
- **Verdict**: SOUND after 5 iterations (iteration 1 opened at REVISE)
- **Findings**: 33 across 5 iterations (2 critical), all FIXED

Run in a loop (review → fix → re-review, max 6 iterations). Fixes were applied by the reviewer on
the recommended option; each iteration is appended below.

## Iteration 1

### Verdicts

| Dimension | Verdict |
|-----------|---------|
| End-State Alignment | FAIL |
| Lean Execution | WARNING |
| Architectural Fitness | PASS |
| Blind Spots | WARNING |
| Plan Completeness | WARNING |

### Grounding
6/6 paths ✓ (Dockerfile, fly.toml, repo-checks.yml, Heartbeat.java, logback-loki.xml, infrastructure.md), 4/4 symbols ✓ (`MaxRAMPercentage=70`, `event=heartbeat`, `[[vm]] memory` guard, liveness group), brief↔plan ✓. One target missing: the "deployment/environment table row" in `docs/index.html` (F7).

### Findings

### F1 — `heap_live_mb` is stale under SerialGC, so the leak verdict rests on a broken signal

- **Severity**: ❌ CRITICAL
- **Impact**: 🔎 MEDIUM — real tradeoff; pause to reason through it
- **Dimension**: End-State Alignment
- **Location**: Critical Implementation Details; Phase 1 §1–2; Phase 2 leak rule and gate
- **Detail**: On a 1-vCPU machine the JVM picks SerialGC. The tenured pool is managed only by the full collector, so its `getCollectionUsage()` changes only after a full GC — zero before the first one, then frozen. At this load full GCs can be absent for a whole soak, so the summed `heap_live_mb` is mostly eden/survivor after young GCs. Both the leak rule ("within 10 % of its value at 6 h") and the Fits gate ("peak `heap_live_mb` ≤ 60 %") read it. The frame asked for live heap after a forced full GC.
- **Fix A ⭐ Recommended**: the hourly report forces a full GC (`MemoryMXBean.gc()`) and logs heap used right after it as `heap_live_mb`; the heartbeat drops the key.
  - Strength: exactly the frame's measurement, with no `jcmd`; a ~100 ms pause once an hour on a 160 MB heap.
  - Tradeoff: one deliberate full GC per hour in prod, for good.
  - Confidence: HIGH — standard HotSpot pool/manager semantics.
  - Blind spot: pause length on a shared CPU is not measured (it will show up in the hourly line timing).
- **Fix B**: drop `heap_live_mb`; judge the leak from the lower envelope of tenured `used`.
  - Strength: no forced GC.
  - Tradeoff: noisy; promotion makes the envelope hard to read without full GCs.
  - Confidence: MED.
  - Blind spot: may not separate leak from growth at all.
- **Decision**: FIXED (Fix A)

### F2 — Budget has no row for native memory that NMT does not track

- **Severity**: ⚠️ WARNING
- **Impact**: 🔎 MEDIUM — real tradeoff; pause to reason through it
- **Dimension**: Blind Spots
- **Location**: Phase 2 — budget table
- **Detail**: RSS = heap + NMT-tracked native + untracked native (glibc malloc arenas, the mapped CDS archive, native libraries). The OS row is `MemTotal − rss − available`, so the untracked part is in neither that row nor any JVM row, and the heap row would silently absorb it. On small containers glibc arena growth is the classic source of this gap.
- **Fix**: add an "Untracked native" row = peak of `rss_mb − nmt_total_committed_mb` (floor 0) × 1.5; if it exceeds 40 MB, set `MALLOC_ARENA_MAX=2` in `fly.toml` `[env]` in Phase 3.
- **Decision**: FIXED

### F3 — Deploy 1 ships `-Xmx160m` with no check that the app runs in it

- **Severity**: ⚠️ WARNING
- **Impact**: 🔎 MEDIUM — real tradeoff; pause to reason through it
- **Dimension**: Blind Spots
- **Location**: Phase 1 — Success Criteria
- **Detail**: 160 MB is unmeasured (today's committed heap is unknown). Phase 3 has a container boot check, Phase 1 has none. A heap that is too small means OOM exits, each spending one of Fly's restart retries (F4).
- **Fix**: add a Phase 1 container check (boot under `--memory=461m`, liveness UP, the boot heartbeat in the console shows `heap_committed_mb` ≤ 160, no `OutOfMemoryError`), and a fallback in the Implementation Note: an OOM exit in prod → raise to `-Xmx224m` and redeploy.
- **Decision**: FIXED

### F4 — Recovery depends on a restart policy nothing declares

- **Severity**: ⚠️ WARNING
- **Impact**: 🔎 MEDIUM — real tradeoff; pause to reason through it
- **Dimension**: Blind Spots
- **Location**: Current State; Phase 1 §5–6
- **Detail**: Every self-heal (watchdog exit 3, `ExitOnOutOfMemoryError`) assumes the live machine's `on-failure`/10 retries. `fly.toml` does not declare `[[restart]]`, so it is live state a redeploy or `fly machine update` can change — the same drift the file's header and the `[[vm]] memory` guard exist to prevent. Whether Fly resets the retry count after a healthy run is also unverified.
- **Fix**: declare `[[restart]] policy = "on-failure"`, `retries = 10`, `processes = ["app"]` in Phase 1, guard it in CI, check the live config after deploy, and record the reset semantics as an unverified assumption.
- **Decision**: FIXED

### F5 — The 7-day proof does not require 7 days of uptime

- **Severity**: ⚠️ WARNING
- **Impact**: 🔎 MEDIUM — real tradeoff; pause to reason through it
- **Dimension**: End-State Alignment
- **Location**: Phase 6 — 6.1, 6.3, 6.6
- **Detail**: The failure shows up after 23 h–6.4 d of *uptime*. 6.1 only excludes deploys that change `Dockerfile`/`fly.toml`, so any backend feature deploy in the window resets uptime and the week can pass without the machine ever being older than the v35 failure. 6.3 (probe min = 1) also contradicts 6.6's deploy exception.
- **Fix**: require one uninterrupted boot ≥ 7 d (machine start time from Fly), freeze backend deploys for the window, drop the deploy exception.
- **Decision**: FIXED

### F6 — `-Xss512k` buys almost nothing and the thread row is mis-specified

- **Severity**: ⚠️ WARNING
- **Impact**: 🏃 LOW — quick decision; fix is obvious and narrowly scoped
- **Dimension**: Lean Execution
- **Location**: Phase 2 budget (thread row); Phase 3 §1–2
- **Detail**: Stacks are reserved, then committed as touched, so halving `-Xss` saves little resident memory but risks `StackOverflowError` in deep Spring/Hibernate/Jackson stacks. "thread cap × 512 KB" and "measured peak thread count + 10" conflate Tomcat workers with all JVM threads (GC, JIT, Hikari, loki4j, schedulers).
- **Fix**: drop `-Xss512k`; thread row = NMT `Thread` committed peak × 1.25; `server.tomcat.threads.max=20`, justified by concurrency, not by the budget.
- **Decision**: FIXED

### F7 — Phase 5 names a docs table that does not exist and misses a claim this plan disproves

- **Severity**: ⚠️ WARNING
- **Impact**: 🏃 LOW — quick decision; fix is obvious and narrowly scoped
- **Dimension**: Plan Completeness
- **Location**: Phase 5 §1
- **Detail**: `docs/index.html` has no deployment/environment table (sections: overview, architecture, code-map, decisions, backend, ai-communication, flows, data, cicd, roadmap, glossary). Meanwhile `#flows` (line ~2817) says a dead scheduler tick "becomes a Fly restart instead of silence" — false per this plan's own finding that the HTTP check only routes traffic.
- **Fix**: target the `#architecture` deployment prose instead, and correct the `#flows` restart claim.
- **Decision**: FIXED

### F8 — Two deploys, one branch: PR and Linear mechanics unstated

- **Severity**: 💡 OBSERVATION
- **Impact**: 🏃 LOW — quick decision; fix is obvious and narrowly scoped
- **Dimension**: Plan Completeness
- **Location**: Implementation Approach
- **Detail**: Deploy 1 merges to `master` before Phase 3 exists, but the plan names one Linear branch and does not say what happens to DEV-65's status between the PRs.
- **Fix**: state the two PRs, the second branch name, and that DEV-65 stays In Progress until Phase 6.
- **Decision**: FIXED

## Iteration 2 (fresh, unanchored reviewer; claims spot-checked)

Verdict before fixes: REVISE — 1 critical, 5 warnings, 2 observations. All fixed.

| ID | Sev | Finding | Decision |
|----|-----|---------|----------|
| F9 | ❌ CRITICAL | `| json` makes each memory field a label, so `min_over_time(... unwrap ...)` yields one short series per heartbeat line and `2doai-low-memory` never completes `for = 15m`; same for 2.2's count | FIXED — `min(...)` / `sum(...)` wrappers; 2.2 and 4.3 assert exactly one series |
| F10 | ⚠️ WARNING | Watchdog exit code 3 collides with HotSpot `ExitOnOutOfMemoryError` (also 3) | FIXED — exit 70; runbook names both |
| F11 | ⚠️ WARNING | Stopping `LoggerContext` does not reliably flush loki4j (`LokiLogLineTest.java:152-155`), and the critical alert keys on that line | FIXED — 7 s wait past the 5 s batch timer, then a bounded 3 s stop, then halt |
| F12 | ⚠️ WARNING | Boot's console pattern has no `%kvp`, so `docker logs`/`fly logs` show no figures; 1.6 and 3.6 could not pass | FIXED — new Phase 1 §2a: `CONSOLE_LOG_PATTERN` with `%kvp` in `logback-spring.xml` |
| F13 | ⚠️ WARNING | With swap, low `MemAvailable` alone is not pressure; a needless restart spends a Fly retry | FIXED — breach = low `MemAvailable` AND `psi_full_avg60` ≥ 10 (fallback when there is no PSI file); 3.6 sets the threshold to 0 for the container test |
| F14 | ⚠️ WARNING | `VmRSS` includes file pages, which `MemAvailable` also counts, so the OS and untracked-native rows were wrong | FIXED — probe reads `RssAnon`/`RssFile`; new file-working-set row; untracked = anon − (NMT − heap committed + heap used) |
| F15 | 💡 OBS | "Budget closes" cannot fail (the heap is the remainder); "by construction" overstated | FIXED — 2.4 now "Budget is consistent"; end state says "caps or measured × multiplier + margin" |
| F16 | 💡 OBS | 3.9 "drop < 10 MB" can fail a correct budget | FIXED — assert stays above 2× floor. Reviewer's "registered address gets no mail" was wrong since DEV-62 (verified accounts receive sign-in codes); the owner's account is kept |

## Iteration 3 (fresh, unanchored reviewer)

Verdict before fixes: REVISE — 0 critical, 5 warnings, 3 observations (+2 minor). All fixed.

| ID | Sev | Finding | Decision |
|----|-----|---------|----------|
| F17 | ⚠️ WARNING | Phase 5 put both in PR 2 and "inside the 7-day window" after deploy | FIXED — order on branch 2: 3.1–3.6 → Phase 5 → merge → 3.7–3.9; only Phase 4 runs in the window |
| F18 | ⚠️ WARNING | Exit seam too narrow: tests would sleep 7 s and stop the process-wide LoggerContext | FIXED — `Terminator.terminate(int)` covers flush + halt; recording fake in tests |
| F19 | ⚠️ WARNING | Nothing proves the restart line reaches Loki before halt | FIXED — 3.6 repeats under `prod` with a local Loki capture |
| F20 | ⚠️ WARNING | Fly metrics are bytes; `pressure_full` not a documented Fly metric; PSI presence on Fly unverified | FIXED — `/ 1048576`; pressure from heartbeat `psi_full_avg60` via Loki; 1.8 checks PSI; new "No PSI on Fly" gate |
| F21 | ⚠️ WARNING | Metaspace cap sized from used, flag limits committed | FIXED — NMT `Metaspace` committed |
| F22 | 💡 OBS | Testing Strategy still said exit code 3 | FIXED |
| F23 | 💡 OBS | Direct-buffer OOM bypasses `ExitOnOutOfMemoryError` | FIXED — noted; direct cap minimum 32 MB |
| F24 | 💡 OBS | Untracked-native row mixed samples, ignored swap | FIXED — computed from one hourly line with `rss_anon_mb` + `vm_swap_mb` |
| — | minor | `ProposalScheduler` javadoc repeats the false restart claim; floor override derived from pre-pre-touch data | FIXED — corrected in Phase 5; floor derived from the budget |

## Iteration 4 (fresh, final-pass consistency read)

Verdict before fixes: REVISE — 0 critical, 4 warnings, 3 observations, all wording. All fixed.

| ID | Sev | Finding | Decision |
|----|-----|---------|----------|
| F25 | ⚠️ WARNING | `measurements.md` and the Phase 6 record had no branch or PR | FIXED — branch 2 is cut when Phase 2 starts (`measurements.md` is its first commit); Phase 6 goes in a docs-only third PR |
| F26 | ⚠️ WARNING | The *No PSI* gate override contradicted Phase 3 §4, the "two minutes" claim and the alert threshold | FIXED — override named in §4; "four under fallback"; alert takes the literal 2 × floor |
| F27 | ⚠️ WARNING | Some NMT categories were in no budget row; CDS was subtracted twice | FIXED — "other native" = every remaining category; untracked row adds `nmt_shared_class_space_mb` back |
| F28 | ⚠️ WARNING | Native leak half (hour 24 → end) is vacuous on a 24 h soak | FIXED — hour 6 → end |
| F29–F31 | 💡 OBS | Stale gate count, ambiguous 1.8 pass condition, brief leftovers | FIXED |

## Iteration 5 (fresh, implementer-readiness read)

Verdict before fixes: REVISE — 2 findings, exact-text fixes, design unchanged. Both fixed.

| ID | Sev | Finding | Decision |
|----|-----|---------|----------|
| F32 | ⚠️ WARNING | 3.5 used 421 MB (461 − margin) although the local container excludes the OS row, so the "fit proof" could pass a budget that does not fit | FIXED — limit = 461 − OS cap − margin; path corrected to `backend/compose.yaml` |
| F33 | ⚠️ WARNING | Phase 1 steps write `measurements.md` before its branch exists | FIXED — branch 2 is cut right after the Phase 1 merge |

Everything else was re-verified against the repo (Progress 1:1 mapping, env binding, boot heartbeat, secret-free boot, `%kvp` leaks no addresses, probe label, docs-only PRs skip deploy, endpoints and doc anchors, JVM/Fly facts).

## Final verdict: SOUND

Five iterations, 33 findings, all fixed. The last round found only two exact-text corrections, both now applied, so a sixth round was not run.
