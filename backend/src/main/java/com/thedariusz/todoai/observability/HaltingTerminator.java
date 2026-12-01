package com.thedariusz.todoai.observability;

import java.time.Duration;

import ch.qos.logback.classic.LoggerContext;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;

/**
 * The production {@link Terminator}: gets the last log line out, then halts. The order is the point.
 * Log, then {@code System.exit}, loses the line twice over: loki4j holds a line for up to its 5 s batch
 * timer, and {@code exit} runs shutdown hooks that can hang on a machine stalled for memory.
 *
 * <ol>
 * <li>Sleep 7 s, so loki4j's batch timer fires and its push goes out. Stopping the context alone is
 * not enough: loki4j's drain-on-stop can close its HTTP client before a queued request is sent (the
 * race {@code LokiLogLineTest} documents).</li>
 * <li>Stop the Logback {@code LoggerContext} from a helper thread, waiting at most 3 s.</li>
 * <li>{@link Runtime#halt} whether or not the flush returned — no shutdown hooks.</li>
 * </ol>
 *
 * Covered by the DEV-65 container check (a forced watchdog exit, its line captured by a local Loki
 * stand-in), not by a unit test: it really does stop the JVM.
 */
final class HaltingTerminator implements Terminator {

	private static final Duration BATCH_WAIT = Duration.ofSeconds(7);

	private static final Duration FLUSH_WAIT = Duration.ofSeconds(3);

	@Override
	public void terminate(int exitCode) {
		try {
			Thread.sleep(BATCH_WAIT);
			Thread flush = Thread.ofPlatform().daemon().name("memory-watchdog-flush").start(HaltingTerminator::stopLogging);
			flush.join(FLUSH_WAIT);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		finally {
			Runtime.getRuntime().halt(exitCode);
		}
	}

	private static void stopLogging() {
		ILoggerFactory factory = LoggerFactory.getILoggerFactory();
		if (factory instanceof LoggerContext context) {
			context.stop();
		}
	}

}
