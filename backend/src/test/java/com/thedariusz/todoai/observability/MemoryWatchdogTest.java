package com.thedariusz.todoai.observability;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalLong;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The watchdog's decision, driven sample by sample with a fake probe, a fake clock and a recording
 * terminator — so nothing here sleeps, stops the process-wide logging context, or halts the JVM.
 */
class MemoryWatchdogTest {

	/** floor 20 MB, PSI threshold 10 %, 4 samples in a row, 30 s apart, 10 min grace. */
	private static final MemoryWatchdogProperties PROPS = new MemoryWatchdogProperties(true, 20, 10.0, 4,
			Duration.ofSeconds(30), Duration.ofMinutes(10));

	private static final Instant READY = Instant.parse("2026-12-01T12:00:00Z");

	private final FakeClock clock = new FakeClock(READY);

	private final List<Integer> exits = new ArrayList<>();

	private final List<String> order = new ArrayList<>();

	private final ListAppender<ILoggingEvent> appender = new ListAppender<>() {
		@Override
		protected void append(ILoggingEvent event) {
			order.add("log:" + event.getFormattedMessage());
			super.append(event);
		}
	};

	private OptionalLong memAvailable = OptionalLong.of(200);

	private OptionalDouble psi = OptionalDouble.of(0.0);

	private MemoryWatchdog watchdog;

	@BeforeEach
	void setUp() {
		((Logger) LoggerFactory.getLogger(MemoryWatchdog.class)).addAppender(appender);
		appender.start();
		watchdog = watchdog(PROPS);
	}

	@AfterEach
	void tearDown() {
		((Logger) LoggerFactory.getLogger(MemoryWatchdog.class)).detachAppender(appender);
	}

	@Test
	void haltsWithExitCode70AfterTheConfiguredNumberOfConsecutiveBreaches() {
		pastBootGrace();
		underPressure();

		sample(3);
		assertThat(exits).as("three breaches are not yet four").isEmpty();

		sample(1);
		assertThat(exits).containsExactly(70);
	}

	@Test
	void oneGoodReadingResetsTheCount() {
		pastBootGrace();
		underPressure();
		sample(3);

		memAvailable = OptionalLong.of(200);
		sample(1);
		underPressure();
		sample(3);

		assertThat(exits).isEmpty();
	}

	@Test
	void lowMemoryWithPressureBelowTheThresholdIsNotABreach() {
		pastBootGrace();
		memAvailable = OptionalLong.of(5);
		psi = OptionalDouble.of(9.99);

		sample(10);

		assertThat(exits).as("idle pages swapped out leave MemAvailable low on a healthy machine").isEmpty();
	}

	@Test
	void pressureAtTheThresholdCountsAsABreach() {
		pastBootGrace();
		memAvailable = OptionalLong.of(19);
		psi = OptionalDouble.of(10.0);

		sample(4);

		assertThat(exits).containsExactly(70);
	}

	@Test
	void withoutAPressureFileLowMemoryAloneIsABreach() {
		pastBootGrace();
		memAvailable = OptionalLong.of(5);
		psi = OptionalDouble.empty();

		sample(4);

		assertThat(exits).containsExactly(70);
	}

	@Test
	void memoryAtTheFloorIsNotABreach() {
		pastBootGrace();
		memAvailable = OptionalLong.of(20);
		psi = OptionalDouble.of(50.0);

		sample(10);

		assertThat(exits).isEmpty();
	}

	@Test
	void neverActsDuringTheBootGrace() {
		underPressure();
		clock.advance(Duration.ofMinutes(9));

		sample(10);

		assertThat(exits).as("a floor breached at startup must not spend Fly's restart retries").isEmpty();
	}

	@Test
	void breachesDuringTheGraceDoNotCarryOverPastIt() {
		underPressure();
		clock.advance(Duration.ofMinutes(9));
		sample(3);

		clock.advance(Duration.ofMinutes(1));
		sample(3);

		assertThat(exits).isEmpty();
		sample(1);
		assertThat(exits).containsExactly(70);
	}

	@Test
	void neverActsBeforeTheAppIsReady() {
		MemoryWatchdog notReady = new MemoryWatchdog(this::snapshot, PROPS, exits::add, clock);
		underPressure();
		clock.advance(Duration.ofHours(1));

		for (int i = 0; i < 10; i++) {
			notReady.sample();
		}

		assertThat(exits).isEmpty();
	}

	@Test
	void anAbsentMemAvailableIsNeverABreach() {
		pastBootGrace();
		memAvailable = OptionalLong.empty();
		psi = OptionalDouble.empty();

		sample(10);

		assertThat(exits).as("non-Linux: nothing to read is not an emergency").isEmpty();
	}

	@Test
	void aFailingProbeIsNotABreachAndResetsTheCount() {
		pastBootGrace();
		underPressure();
		sample(3);

		memAvailable = null; // the fake probe throws on a null reading
		watchdog.sample();
		underPressure();
		sample(3);

		assertThat(exits).isEmpty();
		assertThat(appender.list).filteredOn(e -> e.getLevel() == Level.WARN).singleElement()
			.satisfies(e -> assertThat(e.getFormattedMessage()).contains("probe gone"));
	}

	@Test
	void logsTheRestartEventWithItsFiguresBeforeTheHalt() {
		pastBootGrace();
		memAvailable = OptionalLong.of(12);
		psi = OptionalDouble.of(42.5);

		sample(4);

		assertThat(order).as("the line must be logged before the terminator flushes and halts")
			.containsExactly("log:memory watchdog restart", "exit:70");
		ILoggingEvent event = appender.list.getLast();
		assertThat(event.getLevel()).isEqualTo(Level.ERROR);
		assertThat(HeartbeatTest.keyValues(event)).containsExactly(
				java.util.Map.entry("event", "memory_watchdog_restart"),
				java.util.Map.entry("mem_available_mb", 12L),
				java.util.Map.entry("psi_full_avg60", 42.5),
				java.util.Map.entry("floor_mb", 20L),
				java.util.Map.entry("uptime_s", 630L));
	}

	@Test
	void theRestartLineLeavesOutAnAbsentPressureFigure() {
		pastBootGrace();
		memAvailable = OptionalLong.of(12);
		psi = OptionalDouble.empty();

		sample(4);

		assertThat(HeartbeatTest.keyValues(appender.list.getLast())).containsKeys("event", "mem_available_mb")
			.doesNotContainKey("psi_full_avg60");
	}

	@Test
	void haltsOnlyOnce() {
		pastBootGrace();
		underPressure();

		sample(10);

		assertThat(exits).containsExactly(70);
	}

	@Test
	void aDisabledWatchdogStartsNoThread() {
		MemoryWatchdog disabled = new MemoryWatchdog(this::snapshot,
				new MemoryWatchdogProperties(false, 20, 10.0, 4, Duration.ofSeconds(30), Duration.ofMinutes(10)),
				exits::add, clock);

		disabled.start();

		assertThat(disabled.running()).isFalse();
	}

	@Test
	void anEnabledWatchdogRunsOnItsOwnDaemonThreadAndStopsWithTheContext() throws InterruptedException {
		MemoryWatchdog enabled = new MemoryWatchdog(this::snapshot, PROPS, exits::add, clock);

		enabled.start();
		try {
			assertThat(enabled.running()).isTrue();
			Thread thread = Thread.getAllStackTraces().keySet().stream()
				.filter(t -> t.getName().equals(MemoryWatchdog.THREAD_NAME))
				.findFirst()
				.orElseThrow();
			assertThat(thread.isDaemon()).isTrue();
		}
		finally {
			enabled.stop();
		}
		assertThat(enabled.running()).isFalse();
	}

	private MemoryWatchdog watchdog(MemoryWatchdogProperties props) {
		MemoryWatchdog created = new MemoryWatchdog(this::snapshot, props, code -> {
			order.add("exit:" + code);
			exits.add(code);
		}, clock);
		created.ready();
		return created;
	}

	private MemorySnapshot snapshot() {
		if (memAvailable == null) {
			throw new IllegalStateException("probe gone");
		}
		return new MemorySnapshot(HeartbeatTest.JVM, new MemorySnapshot.Os(OptionalLong.empty(), OptionalLong.empty(),
				OptionalLong.empty(), OptionalLong.empty(), memAvailable, OptionalLong.empty(), psi));
	}

	private void underPressure() {
		memAvailable = OptionalLong.of(10);
		psi = OptionalDouble.of(25.0);
	}

	private void pastBootGrace() {
		clock.advance(Duration.ofMinutes(10).plusSeconds(30));
	}

	private void sample(int times) {
		for (int i = 0; i < times; i++) {
			watchdog.sample();
		}
	}

	private static final class FakeClock extends Clock {

		private Instant now;

		FakeClock(Instant now) {
			this.now = now;
		}

		void advance(Duration by) {
			now = now.plus(by);
		}

		@Override
		public Instant instant() {
			return now;
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

	}

}
