package com.thedariusz.todoai.observability;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Restarts the app on purpose when the machine runs out of memory under real pressure, so Fly brings
 * it back in about a minute instead of the kernel freezing it for half an hour (DEV-65). On a memory
 * budget with a 20 MB margin this is the safety net; swap absorbs the smaller spikes.
 *
 * <p><b>The rule.</b> Every {@code sample-interval} it reads {@code MemAvailable} and the
 * {@code full avg60} memory pressure through {@link MemoryProbe}. A reading breaches when available
 * memory is below {@code floor-mb} <em>and</em> pressure is at or above {@code psi-full-threshold}:
 * once swap exists, low {@code MemAvailable} alone is not pressure. Where the kernel has no pressure
 * file, low memory alone breaches. No {@code MemAvailable} at all (not Linux) never breaches, nor does
 * a probe that throws. Any non-breaching reading resets the count. After {@code consecutive-samples}
 * breaches in a row it logs {@code event=memory_watchdog_restart} at {@code error} and hands over to
 * the {@link Terminator}, which flushes the log and halts with exit code {@value #EXIT_CODE}.
 *
 * <p><b>Exit code 70, not 3.</b> {@code -XX:+ExitOnOutOfMemoryError} already exits with 3; the two
 * causes must stay distinguishable in Fly's exit events. Either way the {@code on-failure} restart policy
 * in {@code fly.toml} turns the exit into a restart, and each one spends one of its ten retries.
 *
 * <p><b>Its own thread.</b> It runs on a dedicated daemon thread, never on Spring Boot's shared
 * scheduler thread: that thread is the one that stops ticking during a stall, and a proposal fire can
 * hold it for minutes. It does nothing until the app is ready and for {@code boot-grace} after, so a
 * floor breached at startup cannot burn every restart retry and leave the machine down for good.
 *
 * <p>Off unless {@code APP_MEMORY_WATCHDOG_ENABLED} turns it on — {@code fly.toml} does, in prod only.
 */
@Component
public class MemoryWatchdog {

	static final int EXIT_CODE = 70;

	static final String THREAD_NAME = "memory-watchdog";

	private static final Logger log = LoggerFactory.getLogger(MemoryWatchdog.class);

	private final MemoryProbe memory;

	private final MemoryWatchdogProperties props;

	private final Terminator terminator;

	private final Clock clock;

	/** Logs one WARN per probe outage; touched only by the sampling thread. */
	private final ProbeOutage outage = new ProbeOutage(log, "Memory watchdog probe");

	private volatile Instant readyAt;

	private volatile ScheduledExecutorService executor;

	private int breaches;

	private boolean terminated;

	@Autowired
	public MemoryWatchdog(MemoryProbe memory, MemoryWatchdogProperties props) {
		this(memory, props, new HaltingTerminator(), Clock.systemUTC());
	}

	MemoryWatchdog(MemoryProbe memory, MemoryWatchdogProperties props, Terminator terminator, Clock clock) {
		this.memory = memory;
		this.props = props;
		this.terminator = terminator;
		this.clock = clock;
	}

	@EventListener(ApplicationReadyEvent.class)
	void start() {
		ready();
		if (!props.enabled()) {
			return;
		}
		executor = Executors.newSingleThreadScheduledExecutor(
				Thread.ofPlatform().daemon().name(THREAD_NAME).factory());
		long interval = props.sampleInterval().toMillis();
		executor.scheduleWithFixedDelay(this::sampleSafely, interval, interval, TimeUnit.MILLISECONDS);
		log.info("Memory watchdog on: floor {} MB, pressure threshold {} %, {} samples {} apart, boot grace {}",
				props.floorMb(), props.psiFullThreshold(), props.consecutiveSamples(), props.sampleInterval(),
				props.bootGrace());
	}

	/**
	 * Cancels the periodic sample without interrupting one in progress: an interrupt would cut short
	 * the terminator's wait for the Loki batch and lose the {@code memory_watchdog_restart} line. The
	 * thread is a daemon, so a sample still running never holds the JVM up.
	 */
	@PreDestroy
	void stop() {
		ScheduledExecutorService running = executor;
		if (running != null) {
			running.shutdown();
		}
	}

	boolean running() {
		ScheduledExecutorService running = executor;
		return running != null && !running.isShutdown();
	}

	/** Starts the boot-grace clock. Separate from {@link #start()} so tests drive samples by hand. */
	void ready() {
		readyAt = clock.instant();
	}

	/** One sample: read, judge, and terminate once enough breaches have come in a row. */
	void sample() {
		if (terminated || readyAt == null || inBootGrace()) {
			breaches = 0;
			return;
		}
		MemorySnapshot.Os os;
		try {
			os = memory.read().os();
			outage.recovered();
		}
		catch (RuntimeException e) {
			outage.failed(e);
			breaches = 0;
			return;
		}
		if (!isBreach(os.memAvailable(), os.psiFullAvg60())) {
			breaches = 0;
			return;
		}
		if (++breaches >= props.consecutiveSamples()) {
			terminated = true;
			logRestart(os.memAvailable().getAsLong(), os.psiFullAvg60());
			terminator.terminate(EXIT_CODE);
		}
	}

	private boolean inBootGrace() {
		return clock.instant().isBefore(readyAt.plus(props.bootGrace()));
	}

	private boolean isBreach(OptionalLong memAvailable, OptionalDouble psiFullAvg60) {
		if (memAvailable.isEmpty() || memAvailable.getAsLong() >= props.floorMb()) {
			return false;
		}
		return psiFullAvg60.isEmpty() || psiFullAvg60.getAsDouble() >= props.psiFullThreshold();
	}

	private void logRestart(long memAvailable, OptionalDouble psiFullAvg60) {
		LoggingEventBuilder line = log.atError()
			.addKeyValue("event", "memory_watchdog_restart")
			.addKeyValue("mem_available_mb", memAvailable);
		psiFullAvg60.ifPresent(v -> line.addKeyValue("psi_full_avg60", v));
		line.addKeyValue("floor_mb", props.floorMb())
			.addKeyValue("uptime_s", Duration.between(readyAt, clock.instant()).toSeconds())
			.log("memory watchdog restart");
	}

	/** A task that throws is never rescheduled; the watchdog must outlive any one bad sample. */
	private void sampleSafely() {
		try {
			sample();
		}
		catch (RuntimeException e) {
			log.warn("Memory watchdog sample failed: {}", e.toString());
		}
	}

}
