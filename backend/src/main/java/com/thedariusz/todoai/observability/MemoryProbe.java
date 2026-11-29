package com.thedariusz.todoai.observability;

/**
 * The one place that answers "how much memory are the JVM and the machine using", so the heartbeat,
 * the hourly native-memory report and anything else that needs the figures do not each parse
 * management beans and {@code /proc}. Production wiring: {@link SystemMemoryProbe}.
 */
@FunctionalInterface
public interface MemoryProbe {

	MemorySnapshot read();

}
