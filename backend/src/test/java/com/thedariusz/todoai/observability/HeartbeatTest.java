package com.thedariusz.todoai.observability;

import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;
import org.springframework.scheduling.annotation.Scheduled;

import static org.assertj.core.api.Assertions.assertThat;

class HeartbeatTest {

	static final MemorySnapshot.Jvm JVM = new MemorySnapshot.Jvm(90, 160, 120, 80, 25, 3, 34);

	static final MemorySnapshot.Os OS = new MemorySnapshot.Os(OptionalLong.of(300), OptionalLong.of(250),
			OptionalLong.of(50), OptionalLong.of(10), OptionalLong.of(80), OptionalLong.of(20), OptionalDouble.of(0.42));

	@Test
	void beatLogsTheHeartbeatEventWithTheMemoryFigures() {
		ILoggingEvent event = beatWith(() -> new MemorySnapshot(JVM, OS));

		assertThat(event.getLevel()).isEqualTo(Level.INFO);
		assertThat(event.getFormattedMessage()).isEqualTo("heartbeat");
		assertThat(keyValues(event)).containsExactly(
				Map.entry("event", "heartbeat"),
				Map.entry("heap_used_mb", 90L),
				Map.entry("heap_committed_mb", 160L),
				Map.entry("nonheap_committed_mb", 120L),
				Map.entry("metaspace_used_mb", 80L),
				Map.entry("code_cache_used_mb", 25L),
				Map.entry("direct_mb", 3L),
				Map.entry("threads", 34L),
				Map.entry("rss_mb", 300L),
				Map.entry("rss_anon_mb", 250L),
				Map.entry("rss_file_mb", 50L),
				Map.entry("mem_available_mb", 80L),
				Map.entry("swap_used_mb", 20L),
				Map.entry("psi_full_avg60", 0.42));
	}

	@Test
	void anUnavailableFigureIsOmittedNotSentAsZero() {
		ILoggingEvent event = beatWith(() -> new MemorySnapshot(JVM, MemorySnapshot.Os.UNAVAILABLE));

		assertThat(keyValues(event)).containsKeys("event", "heap_used_mb", "threads")
			.doesNotContainKeys("rss_mb", "rss_anon_mb", "rss_file_mb", "mem_available_mb", "swap_used_mb",
					"psi_full_avg60");
	}

	@Test
	void aFailingProbeDoesNotCostTheBeat() {
		ILoggingEvent event = beatWith(() -> {
			throw new IllegalStateException("MXBean gone");
		});

		assertThat(event.getFormattedMessage()).isEqualTo("heartbeat");
		assertThat(keyValues(event)).containsExactly(Map.entry("event", "heartbeat"));
	}

	@Test
	void aFailingProbeWarnsOncePerOutageNotEveryBeat() {
		AtomicInteger beat = new AtomicInteger();
		// Fails on beats 1, 2 and 4, recovers on beat 3: two outages.
		Heartbeat heartbeat = new Heartbeat(() -> {
			if (beat.incrementAndGet() == 3) {
				return new MemorySnapshot(JVM, OS);
			}
			throw new IllegalStateException("MXBean gone");
		});

		List<ILoggingEvent> events = captured(() -> {
			for (int i = 0; i < 4; i++) {
				heartbeat.beat();
			}
		});

		assertThat(events).filteredOn(e -> e.getLevel() == Level.INFO).hasSize(4);
		assertThat(events).filteredOn(e -> e.getLevel() == Level.WARN)
			.hasSize(2)
			.allSatisfy(e -> assertThat(e.getFormattedMessage()).contains("IllegalStateException", "MXBean gone"));
	}

	@Test
	void beatIsScheduledEveryFiveMinutes() throws NoSuchMethodException {
		Scheduled scheduled = Heartbeat.class.getDeclaredMethod("beat").getAnnotation(Scheduled.class);

		assertThat(scheduled).isNotNull();
		assertThat(scheduled.fixedRate()).isEqualTo(300_000);
	}

	/** The heartbeat line of one beat; a failing probe's WARN is left out, tested on its own above. */
	private static ILoggingEvent beatWith(Supplier<MemorySnapshot> snapshot) {
		List<ILoggingEvent> beats = captured(() -> new Heartbeat(snapshot::get).beat()).stream()
			.filter(e -> e.getLevel() == Level.INFO)
			.toList();
		assertThat(beats).hasSize(1);
		return beats.getFirst();
	}

	private static List<ILoggingEvent> captured(Runnable action) {
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		Logger logger = (Logger) LoggerFactory.getLogger(Heartbeat.class);
		logger.addAppender(appender);
		appender.start();
		try {
			action.run();
		}
		finally {
			logger.detachAppender(appender);
		}
		return appender.list;
	}

	static Map<String, Object> keyValues(ILoggingEvent event) {
		List<KeyValuePair> pairs = event.getKeyValuePairs();
		return pairs.stream().collect(Collectors.toMap(kv -> kv.key, kv -> kv.value, (a, b) -> b,
				java.util.LinkedHashMap::new));
	}

}
