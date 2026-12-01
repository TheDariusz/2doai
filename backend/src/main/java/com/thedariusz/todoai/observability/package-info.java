/**
 * Cross-cutting observability: what 2doai tells the shared Grafana Cloud Loki stack (thedariusz-ops,
 * central logging) beyond its ordinary log lines.
 *
 * <p>Shipping is configuration, not code: {@code logback-spring.xml} attaches the loki4j appender
 * ({@code logback-loki.xml}) under the {@code prod} profile only. The two level helpers here exist
 * because the shared contract wants {@code level} lowercase both as a Loki label and as a JSON key,
 * and Logback renders it uppercase. {@code RedactingJsonLayout} strips the local part of any address
 * from the finished line, because a third-party exception can quote one. A logged exception follows
 * the contract's shape: {@code err} is its type and message only ({@code ErrorSummaryJsonProvider}),
 * and the stack trace follows the message in {@code msg} ({@code MessageWithStackTraceJsonProvider}).
 *
 * <p>Structured fields travel as SLF4J key-value pairs and come out as top-level JSON keys:
 * {@code log.atInfo().addKeyValue("event", "heartbeat").log("heartbeat")}. Alert rules key on
 * {@code event}; a {@code user_id} is the account's UUID, never an address, a name or anything a
 * user typed.
 *
 * <p>Memory (DEV-65): {@code MemoryProbe} is the port that reads the JVM's and the machine's memory
 * figures; {@code Heartbeat} carries them every five minutes and {@code NativeMemoryReport} adds the
 * live heap and the Native Memory Tracking split once an hour, so the memory curve is a Loki query.
 * {@code MemoryWatchdog} reads the same port on its own thread and exits with code 70 through the
 * {@code Terminator} seam when available memory stays under its floor under real pressure, so Fly
 * restarts the app instead of the kernel freezing it.
 */
package com.thedariusz.todoai.observability;
