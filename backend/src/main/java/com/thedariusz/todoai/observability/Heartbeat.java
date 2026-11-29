package com.thedariusz.todoai.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Logs {@code event=heartbeat} every five minutes, so that silence is something an alert can see:
 * the "2doai went quiet" rule in thedariusz-ops fires when no heartbeat arrives within 15 minutes.
 * The HTTP check on {@code /api/ping} proves the web tier answers; this proves the JVM, its
 * scheduler and the log pipeline to Loki are all still alive.
 *
 * <p><b>The memory curve rides on it</b> (DEV-65). Each beat carries a {@link MemorySnapshot} as
 * {@code snake_case} key-value pairs ({@code heap_used_mb}, {@code rss_mb}, {@code mem_available_mb},
 * {@code psi_full_avg60}, …), so the curve is a Loki query, not a shell session on the machine. A
 * figure that cannot be read is left out, never sent as zero, and a probe that fails outright costs
 * the figures, never the beat — the silence alert must not fire because {@code /proc} misbehaved. The
 * failure itself is not silent: {@link ProbeOutage} logs one WARN per outage, so a memory alert that
 * went quiet for lack of data has a stated cause.
 *
 * <p><b>Late, not lost.</b> It shares Spring Boot's single scheduler thread with
 * {@code ProposalScheduler}'s tick. A long fire (a model call plus SMTP) delays the next beat until
 * the thread is free; {@code fixedRate} then runs the overdue beat at once. The 15-minute window
 * tolerates one missed beat, so only a scheduler stuck for two whole periods alerts — which is
 * exactly what should.
 */
@Component
public class Heartbeat {

	private static final Logger log = LoggerFactory.getLogger(Heartbeat.class);

	private final MemoryProbe memory;

	private final ProbeOutage outage = new ProbeOutage(log, "Heartbeat memory probe");

	public Heartbeat(MemoryProbe memory) {
		this.memory = memory;
	}

	@Scheduled(fixedRate = 300_000)
	void beat() {
		LoggingEventBuilder line = log.atInfo().addKeyValue("event", "heartbeat");
		try {
			MemorySnapshot snapshot = memory.read();
			MemorySnapshot.Jvm jvm = snapshot.jvm();
			line.addKeyValue("heap_used_mb", jvm.heapUsed())
				.addKeyValue("heap_committed_mb", jvm.heapCommitted())
				.addKeyValue("nonheap_committed_mb", jvm.nonHeapCommitted())
				.addKeyValue("metaspace_used_mb", jvm.metaspaceUsed())
				.addKeyValue("code_cache_used_mb", jvm.codeCacheUsed())
				.addKeyValue("direct_mb", jvm.direct())
				.addKeyValue("threads", jvm.threads());
			MemorySnapshot.Os os = snapshot.os();
			os.rss().ifPresent(v -> line.addKeyValue("rss_mb", v));
			os.rssAnon().ifPresent(v -> line.addKeyValue("rss_anon_mb", v));
			os.rssFile().ifPresent(v -> line.addKeyValue("rss_file_mb", v));
			os.memAvailable().ifPresent(v -> line.addKeyValue("mem_available_mb", v));
			os.swapUsed().ifPresent(v -> line.addKeyValue("swap_used_mb", v));
			os.psiFullAvg60().ifPresent(v -> line.addKeyValue("psi_full_avg60", v));
			outage.recovered();
		}
		catch (RuntimeException e) {
			// The figures are lost for this beat; the beat itself is not.
			outage.failed(e);
		}
		line.log("heartbeat");
	}

}
