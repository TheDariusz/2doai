package com.thedariusz.todoai.observability;

import java.nio.file.Path;

import org.springframework.stereotype.Component;

/**
 * The production {@link MemoryProbe}: this JVM's management beans ({@link JvmMemoryProbe}) plus the
 * machine's {@code /proc} ({@link ProcMemoryProbe}). Where {@code /proc} is absent — macOS dev, any
 * non-Linux CI — the OS half is simply empty.
 */
@Component
class SystemMemoryProbe implements MemoryProbe {

	private final JvmMemoryProbe jvm = new JvmMemoryProbe();

	private final ProcMemoryProbe proc = new ProcMemoryProbe(Path.of("/proc"));

	@Override
	public MemorySnapshot read() {
		return new MemorySnapshot(jvm.read(), proc.read());
	}

}
