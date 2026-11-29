package com.thedariusz.todoai.observability;

import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.management.ObjectName;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Logs {@code event=nmt_summary} once an hour: the live heap and the JVM's native memory split by
 * category — the two numbers the DEV-65 memory budget is sized from and the leak question is answered
 * with. The production image is a JRE with no {@code jcmd}, so both are read in-process.
 *
 * <p><b>Live heap.</b> {@code heap_live_mb} is heap used right after a full collection this report
 * forces itself. Under SerialGC (one vCPU) the tenured pool's post-collection usage moves only on a
 * full GC, which may never happen at this load, so it cannot stand in. The forced collection pauses the
 * app for about a tenth of a second once an hour. Read its trend over hours, not one sample: a steady
 * climb is a leak, a flat line is not.
 *
 * <p><b>Accepted trade-off: the collection under swap.</b> A full collection touches every page of the
 * heap, so heap pages already swapped out (the machine has 512 MB of swap) are read back first, and the
 * pause can stretch from a tenth of a second to seconds — on the scheduler thread the heartbeat and
 * {@code ProposalScheduler} share, at the moment memory is already tight. It is not skipped under
 * pressure: that would drop the {@code heap_live_mb} sample from exactly the hours the leak question is
 * about. A late heartbeat is tolerated (see {@link Heartbeat}); a stall long enough to miss two beats
 * would fire the silence alert, which is the right signal for a machine in that state. Revisit if the
 * {@code nmt_summary} lines show {@code vm_swap_mb} well above zero as a matter of course.
 *
 * <p><b>Native memory.</b> {@code nmt_<category>_mb} per Native Memory Tracking category (lower-cased,
 * non-alphanumerics to {@code _}) plus {@code nmt_total_committed_mb}, all committed, from the
 * {@code vmNativeMemory} diagnostic command. It needs {@code -XX:NativeMemoryTracking=summary}
 * (Dockerfile); without it the line still goes out, with no {@code nmt_*} keys. Alongside: the
 * process's {@code rss_anon_mb} and {@code vm_swap_mb} at the same moment, so untracked native memory
 * (glibc arenas) is {@code rss_anon + vm_swap − (nmt_total − nmt_shared_class_space)} from one line.
 */
@Component
public class NativeMemoryReport {

	private static final Logger log = LoggerFactory.getLogger(NativeMemoryReport.class);

	private static final Pattern TOTAL = Pattern.compile("^Total: reserved=\\d+KB, committed=(\\d+)KB");

	private static final Pattern CATEGORY = Pattern.compile("^-\\s+(.+?) \\(reserved=\\d+KB, committed=(\\d+)KB");

	private static final Pattern NON_ALPHANUMERIC = Pattern.compile("[^a-z0-9]+");

	/** The JVM operations this report needs, behind a seam so the unit test does not collect for real. */
	interface Diagnostics {

		void fullGc();

		long heapUsedBytes();

		/** The {@code VM.native_memory summary} text, or an explanation when NMT is off. */
		String nativeMemorySummary();

	}

	private final MemoryProbe memory;

	private final Diagnostics diagnostics;

	private final ProbeOutage outage = new ProbeOutage(log, "Native memory report's memory probe");

	@Autowired
	public NativeMemoryReport(MemoryProbe memory) {
		this(memory, new PlatformDiagnostics());
	}

	NativeMemoryReport(MemoryProbe memory, Diagnostics diagnostics) {
		this.memory = memory;
		this.diagnostics = diagnostics;
	}

	@Scheduled(fixedRate = 3_600_000, initialDelay = 3_600_000)
	void report() {
		diagnostics.fullGc();
		long heapLive = MemorySnapshot.bytesToMb(diagnostics.heapUsedBytes());
		LoggingEventBuilder line = log.atInfo()
			.addKeyValue("event", "nmt_summary")
			.addKeyValue("heap_live_mb", heapLive);
		try {
			MemorySnapshot.Os os = memory.read().os();
			os.rssAnon().ifPresent(v -> line.addKeyValue("rss_anon_mb", v));
			os.vmSwap().ifPresent(v -> line.addKeyValue("vm_swap_mb", v));
			outage.recovered();
		}
		catch (RuntimeException e) {
			// The figures are lost for this hour; the line and the live heap are not.
			outage.failed(e);
		}
		parse(diagnostics.nativeMemorySummary()).forEach(line::addKeyValue);
		line.log("nmt summary");
	}

	/**
	 * Committed megabytes per category, keyed as logged; empty when the text holds no {@code Total}
	 * line (NMT off, or the command failed).
	 */
	static Map<String, Long> parse(String summary) {
		Map<String, Long> committed = new LinkedHashMap<>();
		summary.lines().forEach(line -> {
			Matcher total = TOTAL.matcher(line);
			Matcher category = CATEGORY.matcher(line);
			if (total.find()) {
				committed.put("nmt_total_committed_mb", MemorySnapshot.kbToMb(Long.parseLong(total.group(1))));
			}
			else if (category.find()) {
				committed.put("nmt_" + key(category.group(1)) + "_mb",
						MemorySnapshot.kbToMb(Long.parseLong(category.group(2))));
			}
		});
		return committed.containsKey("nmt_total_committed_mb") ? committed : Map.of();
	}

	private static String key(String category) {
		return NON_ALPHANUMERIC.matcher(category.strip().toLowerCase(Locale.ROOT)).replaceAll("_");
	}

	private static final class PlatformDiagnostics implements Diagnostics {

		@Override
		public void fullGc() {
			ManagementFactory.getMemoryMXBean().gc();
		}

		@Override
		public long heapUsedBytes() {
			return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
		}

		@Override
		public String nativeMemorySummary() {
			try {
				Object answer = ManagementFactory.getPlatformMBeanServer()
					.invoke(new ObjectName("com.sun.management:type=DiagnosticCommand"), "vmNativeMemory",
							new Object[] { new String[] { "summary" } }, new String[] { String[].class.getName() });
				return String.valueOf(answer);
			}
			catch (Exception e) {
				log.warn("Native memory summary unavailable: {}", e.toString());
				return "";
			}
		}

	}

}
