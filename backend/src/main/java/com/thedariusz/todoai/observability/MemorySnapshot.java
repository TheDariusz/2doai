package com.thedariusz.todoai.observability;

import java.util.OptionalDouble;
import java.util.OptionalLong;

/**
 * How much memory the JVM and the machine it runs on are using, at one moment, in whole megabytes
 * (rounded down) unless noted. Read through {@link MemoryProbe}; logged by {@link Heartbeat} and
 * {@link NativeMemoryReport}.
 *
 * <p>The two halves come from different sources and fail differently. The JVM's own figures are always
 * there. The OS figures come from Linux {@code /proc} and are optional: on macOS, or on a kernel
 * without pressure-stall information, a figure is empty — never zero, which would read as "no memory
 * in use".
 */
public record MemorySnapshot(Jvm jvm, Os os) {

	private static final long MB = 1024 * 1024;

	/**
	 * What the JVM reports about itself through its management beans.
	 *
	 * @param heapUsed heap in use, garbage included — not the live set (see {@link NativeMemoryReport})
	 * @param heapCommitted heap the JVM has claimed from the OS
	 * @param nonHeapCommitted every non-heap pool claimed: metaspace, compressed class space, code cache
	 * @param metaspaceUsed the {@code Metaspace} pool in use
	 * @param codeCacheUsed the code-cache pools in use, summed
	 * @param direct direct and mapped NIO buffers, summed
	 * @param threads live thread count — a count, not megabytes
	 */
	public record Jvm(long heapUsed, long heapCommitted, long nonHeapCommitted, long metaspaceUsed,
			long codeCacheUsed, long direct, long threads) {
	}

	/**
	 * What Linux reports about the process and the machine.
	 *
	 * @param rss {@code VmRSS} of {@code /proc/self/status}
	 * @param rssAnon {@code RssAnon}: anonymous pages — heap, stacks, malloc
	 * @param rssFile {@code RssFile}: file-backed pages — the JDK's mapped modules, CDS archive and jars
	 * @param vmSwap {@code VmSwap}: this process's pages in swap
	 * @param memAvailable {@code MemAvailable} of {@code /proc/meminfo}: the machine's headroom
	 * @param swapUsed {@code SwapTotal − SwapFree} of {@code /proc/meminfo}
	 * @param psiFullAvg60 the {@code full avg60} of {@code /proc/pressure/memory}: the percentage of the
	 *        last minute in which every task was stalled waiting for memory
	 */
	public record Os(OptionalLong rss, OptionalLong rssAnon, OptionalLong rssFile, OptionalLong vmSwap,
			OptionalLong memAvailable, OptionalLong swapUsed, OptionalDouble psiFullAvg60) {

		/** Not on Linux: nothing to read. */
		public static final Os UNAVAILABLE = new Os(OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(),
				OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(), OptionalDouble.empty());
	}

	/** Whole megabytes, rounded down; a negative byte count (a pool reporting "undefined") is zero. */
	static long bytesToMb(long bytes) {
		return Math.max(bytes, 0) / MB;
	}

	static long kbToMb(long kilobytes) {
		return Math.max(kilobytes, 0) / 1024;
	}

}
