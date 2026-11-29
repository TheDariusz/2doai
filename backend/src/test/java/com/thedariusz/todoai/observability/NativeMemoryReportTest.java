package com.thedariusz.todoai.observability;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import static org.assertj.core.api.Assertions.assertThat;

class NativeMemoryReportTest {

	private static final MemorySnapshot.Os OS = new MemorySnapshot.Os(OptionalLong.of(300), OptionalLong.of(250),
			OptionalLong.of(50), OptionalLong.of(12), OptionalLong.of(80), OptionalLong.of(20), OptionalDouble.empty());

	@Test
	void parsesEveryCategoryOfACapturedSummaryIntoMegabytes() throws IOException {
		Map<String, Long> parsed = NativeMemoryReport.parse(capturedSummary());

		assertThat(parsed).containsEntry("nmt_total_committed_mb", 168L)
			.containsEntry("nmt_java_heap_mb", 64L)
			.containsEntry("nmt_class_mb", 1L)
			.containsEntry("nmt_thread_mb", 0L)
			.containsEntry("nmt_code_mb", 9L)
			.containsEntry("nmt_gc_mb", 55L)
			.containsEntry("nmt_metaspace_mb", 10L)
			.containsEntry("nmt_shared_class_space_mb", 13L)
			.containsEntry("nmt_native_memory_tracking_mb", 1L)
			.containsEntry("nmt_arena_chunk_mb", 7L)
			.containsEntry("nmt_object_monitors_mb", 0L)
			.hasSize(22);
	}

	@Test
	void reportsLiveHeapAfterAForcedCollectionAndTheNmtCategories() throws IOException {
		List<String> calls = new ArrayList<>();
		FakeDiagnostics diagnostics = new FakeDiagnostics(calls, capturedSummary());

		ILoggingEvent event = report(diagnostics);

		assertThat(calls).as("the collection comes before the heap is read").containsExactly("gc", "heap", "nmt");
		assertThat(event.getLevel()).isEqualTo(Level.INFO);
		assertThat(HeartbeatTest.keyValues(event)).containsEntry("event", "nmt_summary")
			.containsEntry("heap_live_mb", 42L)
			.containsEntry("rss_anon_mb", 250L)
			.containsEntry("vm_swap_mb", 12L)
			.containsEntry("nmt_total_committed_mb", 168L)
			.containsEntry("nmt_metaspace_mb", 10L);
	}

	@Test
	void withNmtOffTheLineStillCarriesTheLiveHeap() {
		ILoggingEvent event = report(new FakeDiagnostics(new ArrayList<>(), "Native memory tracking is not enabled\n"));

		assertThat(HeartbeatTest.keyValues(event)).containsEntry("event", "nmt_summary")
			.containsEntry("heap_live_mb", 42L)
			.doesNotContainKey("nmt_total_committed_mb")
			.allSatisfy((key, value) -> assertThat(key).doesNotStartWith("nmt_"));
	}

	@Test
	void aFailingProbeWarnsOncePerOutageAndKeepsTheLine() {
		NativeMemoryReport report = new NativeMemoryReport(() -> {
			throw new IllegalStateException("/proc gone");
		}, new FakeDiagnostics(new ArrayList<>(), ""));

		List<ILoggingEvent> events = captured(() -> {
			report.report();
			report.report();
		});

		assertThat(events).filteredOn(e -> e.getLevel() == Level.INFO)
			.hasSize(2)
			.allSatisfy(e -> assertThat(HeartbeatTest.keyValues(e)).containsEntry("heap_live_mb", 42L));
		assertThat(events).filteredOn(e -> e.getLevel() == Level.WARN)
			.singleElement()
			.satisfies(e -> assertThat(e.getFormattedMessage()).contains("IllegalStateException", "/proc gone"));
	}

	@Test
	void reportsHourlyStartingAnHourAfterBoot() throws NoSuchMethodException {
		Scheduled scheduled = NativeMemoryReport.class.getDeclaredMethod("report").getAnnotation(Scheduled.class);

		assertThat(scheduled.fixedRate()).isEqualTo(3_600_000);
		assertThat(scheduled.initialDelay()).isEqualTo(3_600_000);
	}

	private static ILoggingEvent report(NativeMemoryReport.Diagnostics diagnostics) {
		List<ILoggingEvent> events = captured(
				() -> new NativeMemoryReport(() -> new MemorySnapshot(HeartbeatTest.JVM, OS), diagnostics).report());
		assertThat(events).hasSize(1);
		return events.getFirst();
	}

	private static List<ILoggingEvent> captured(Runnable action) {
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		Logger logger = (Logger) LoggerFactory.getLogger(NativeMemoryReport.class);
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

	private static String capturedSummary() throws IOException {
		try (var in = NativeMemoryReportTest.class.getResourceAsStream("/observability/nmt-summary.txt")) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private record FakeDiagnostics(List<String> calls, String summary) implements NativeMemoryReport.Diagnostics {

		@Override
		public void fullGc() {
			calls.add("gc");
		}

		@Override
		public long heapUsedBytes() {
			calls.add("heap");
			return 42L * 1024 * 1024 + 5;
		}

		@Override
		public String nativeMemorySummary() {
			calls.add("nmt");
			return summary;
		}

	}

}
