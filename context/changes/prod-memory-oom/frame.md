# Frame Brief: Production backend runs out of memory every 1–2 days

> Framing step before /10x-plan. This document captures what is *actually*
> at issue, separated from what was initially assumed.

## Reported Observation

The prod Fly machine (`2doai`, shared-cpu-1x, 512 MB) works for ~23–44 h after a start, then stops
responding for 15–35 min: the scheduler heartbeat drifts by minutes, Hikari logs "thread starvation or
clock leap", logs reach Fly 4–5 min late, Loki pushes time out. On 27.11 20:14 UTC the kernel killed it
(`exit_code=137, oom_killed=true`); on 29.11 it came back only after a manual restart at 16:52.

## Initial Framing (preserved)

- **User's stated cause or approach**: a slow memory leak (heap or native, unknown which);
  `-XX:MaxRAMPercentage=70` leaves only ~150 MB outside the heap; possibly the DEV-63 due-date
  reminder scheduler.
- **User's proposed direction**: take `jcmd` heap/native snapshots a few hours apart, find what grows,
  fix it; harden the JVM (`-XX:+ExitOnOutOfMemoryError`, heap dump, NMT; maybe 60 % or 1 GB).
- **Pre-dispatch narrowing**: whether it happened before v37 — *not sure / no data*. Main concern —
  *the memory growth itself* (not the zombie window). Memory curve — *haven't looked*.

## Dimension Map

1. **Session store in heap** — anonymous traffic mints sessions that live 30 d (`server.servlet.session.timeout=30d`).
2. **In-app accumulators** — scheduler maps (DEV-63 reminder, proposal), caches, throttles grow without eviction.  ← initial framing
3. **Loki appender buffering** — the log queue grows while pushes fail.
4. **Memory budget overcommitted** — no leak needed: the JVM is allowed to grow far past what the VM has, so ordinary heap expansion exhausts it.

## Hypothesis Investigation

| Hypothesis | Evidence | Verdict |
| --- | --- | --- |
| 1. Anonymous sessions accumulate | Request cache disabled (`security/SecurityConfig.java` ~86-89, 127), CSRF in a cookie, failed login creates no session (`session/SessionController.java:103-111`); pinned by `AuthApiTest.java:386` `doesNotCreateASessionForAnAnonymousRequest`. Only logins add a session (KB/day). | NONE |
| 2. Scheduler / cache leak (incl. DEV-63) | `reminder/ReminderScheduler.java:85` map is drained on fire, expiry, edit, delete, erasure (`:131-132,152,157,166,192`); size = owed reminders. Logs: "Due-date reminders loaded: 0 pending" at every boot. `ProposalScheduler.java:69` = one entry per account. `VerificationThrottle` LRU capped at 10 k. No statics/ThreadLocals. | NONE (from code; not yet proven at runtime) |
| 3. Loki appender queue | `logback-loki.xml` keeps loki4j's bounded, drop-on-full queue; log volume ≈ heartbeat every 5 min. Push timeouts appear only *during* the hang. | NONE as cause; symptom |
| 4. Budget overcommitted | Fly Prometheus (`fly_instance_memory_*`, 30 d): **MemTotal 461 MB**; **available only ~80–85 MB right after every boot**, then falling in 5–10 MB steps; ≤ 10 MB for hours before each death; **v35 already sat at 5–8 MB on 19–21.11**. JVM heap cap = 70 % of 461 ≈ 320 MB, never reached — the VM runs out first. No swap (`swap_total` = 0). `infrastructure.md:54,86` warned "512 MB is the floor and may be tight". | STRONG |

## Narrowing Signals

- **Not new with DEV-63.** Synthetic probes show prod **down ~4 days, 21.11 ~13:00 → 25.11 ~17:00 UTC**
  under v35. The last heartbeat was at 21.11 06:55, after ~6.4 d of uptime, at 5–8 MB available. You
  restarted it by hand. "v35 ran 11 days" in DEV-65 is wrong.
- **Each drop follows *first use* of a code path.** 27.11 10:39:57 is the first e-mail since boot
  (`SmtpEmailSender: Delivered`). In the same 5-min sample, available memory falls 41 → 18 MB. A login
  plus a second mail at 11:48 take it to ~10 MB, and the kernel kills it at 20:14. This is a one-time
  jump in heap/metaspace/code from loading mail, TLS and proposal code. A leak would show a steady
  climb instead.
- **The second run sent no mail** and still fell in steps (28.11 08:00, 19:30; 29.11 05:30, 08:30,
  14:00), with a final ~23 MB drop at ~16:15–16:20. You had done nothing at that time. That fits the
  JVM committing more heap pages (SerialGC on 1 vCPU grows the heap and rarely gives it back). It is
  equally what a slow leak would look like. **The curve alone cannot separate the two.**
- Time to failure changes from run to run (6.4 d on v35, 23 h and 44 h on v37), and it falls when
  there is more activity (mails, logins). A fixed budget hit at different speeds explains that. A
  per-version leak explains it less well.

## Cross-System Convention

A JVM in a small VM with no swap must keep heap max plus non-heap below what the box has, or the kernel
reclaims page cache (the JDK's mapped jars and modules) until the process stalls. That is the
"alive but frozen" pattern seen here, and the OOM killer comes only afterwards. The usual fix is to size
the heap from measured non-heap use, not from a percentage. The lessons file already treats
"OOM-kill on the 512 MB machine" as a routine event (Neon entry). So the risk was known but never
measured.

## Reframed Problem Statement

> **The actual problem to plan around is**: the JVM's permitted footprint is larger than the 461 MB
> VM it runs in. After boot only ~80 MB is left, so the normal one-time growth that comes from
> using the app (first mail, logins, heap commits) exhausts the machine within hours to days, whether
> or not anything leaks.

Your leak hypothesis is not ruled out, but nothing supports it yet. The code shows no unbounded
structure, and the curve is step-shaped. The heap never hits its own ceiling, so the JVM never
throws `OutOfMemoryError`. **`-XX:+ExitOnOutOfMemoryError` would not fire in this failure.** The
kernel stalls the process and then kills it first. Fly's HTTP check only routes traffic and does not
restart a hung machine. That is why 21.11 turned into a 4-day outage.

## Confidence

**MEDIUM.** It is HIGH that the budget is overcommitted and that this alone explains the observation
(30 days of Fly metrics, the v35 recurrence, the step-on-first-use pattern). Whether a leak also
exists stays open. It needs one runtime measurement: live heap after a forced full GC, compared
across ~6 h (`jcmd 1 GC.run` → `GC.heap_info` / `GC.class_histogram`), plus
`-XX:NativeMemoryTracking=summary` to split heap from native. This does not block planning. The plan
should include that measurement as its verification step and not assume its outcome.

## What Changes for /10x-plan

Plan around **making the JVM's total footprint fit the machine with measured headroom**: an
explicit heap/non-heap budget derived from real RSS and NMT numbers, versus more machine memory.
Verify it against the Fly `mem_available` curve over ≥ 7 days. The leak hunt becomes a
measurement step inside the plan, not its premise. Any "fail fast" hardening has to act on kernel
memory pressure, not on Java `OutOfMemoryError`.

## References

- `backend/Dockerfile:17` — `java -XX:MaxRAMPercentage=70 -jar app.jar` (unchanged since 2026-06-08)
- `fly.toml` `[[vm]]` — shared-cpu-1x, 512 MB, no `swap_size_mb`; HTTP check on `/actuator/health/liveness`
- `backend/src/main/resources/application.properties` — `server.servlet.session.timeout=30d`
- `reminder/ReminderScheduler.java:85,118`, `proposal/ProposalScheduler.java:69`, `auth/VerificationThrottle.java:62`
- `context/foundation/infrastructure.md:54,86` — 512 MB "floor, may be tight"
- Fly Prometheus `https://api.fly.io/prometheus/personal` — `fly_instance_memory_mem_available|mem_total|cached|pressure_full{app="2doai"}`
  (auth header `Authorization: FlyV1 $(fly auth token)`)
- Grafana: `probe_success{instance=~".*2doai.*"}` (outage 21–25.11); Loki `{service="2doai", env="prod"}` (boots, `SmtpEmailSender` deliveries)
- Linear DEV-65
