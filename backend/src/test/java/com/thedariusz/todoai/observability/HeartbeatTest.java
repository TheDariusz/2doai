package com.thedariusz.todoai.observability;

import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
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
	void beatIsScheduledEveryFiveMinutes() throws NoSuchMethodException {
		Scheduled scheduled = Heartbeat.class.getDeclaredMethod("beat").getAnnotation(Scheduled.class);

		assertThat(scheduled).isNotNull();
		assertThat(scheduled.fixedRate()).isEqualTo(300_000);
	}

	private static ILoggingEvent beatWith(Supplier<MemorySnapshot> snapshot) {
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		Logger logger = (Logger) LoggerFactory.getLogger(Heartbeat.class);
		logger.addAppender(appender);
		appender.start();
		try {
			new Heartbeat(snapshot::get).beat();
		}
		finally {
			logger.detachAppender(appender);
		}
		assertThat(appender.list).hasSize(1);
		return appender.list.getFirst();
	}

	static Map<String, Object> keyValues(ILoggingEvent event) {
		List<KeyValuePair> pairs = event.getKeyValuePairs();
		return pairs.stream().collect(Collectors.toMap(kv -> kv.key, kv -> kv.value, (a, b) -> b,
				java.util.LinkedHashMap::new));
	}

}
