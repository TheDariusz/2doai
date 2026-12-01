package com.thedariusz.todoai.observability;

/**
 * Ends the process on purpose. One seam for the whole flush-and-halt step, so the
 * {@link MemoryWatchdog} unit test records the call instead of sleeping, stopping the process-wide
 * logging context (which would silence every log-capturing test after it in the same fork) or halting
 * the JVM. Production: {@link HaltingTerminator}.
 */
@FunctionalInterface
interface Terminator {

	void terminate(int exitCode);

}
