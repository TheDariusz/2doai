package com.thedariusz.todoai.observability;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;

/**
 * Reads the JVM half of a {@link MemorySnapshot} from the platform management beans. Pools are matched
 * by the names HotSpot gives them ({@code Metaspace}, {@code CodeHeap '…'} or {@code CodeCache}); a
 * pool that reports no usage counts as zero.
 */
class JvmMemoryProbe {

	MemorySnapshot.Jvm read() {
		MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
		MemoryUsage heap = memory.getHeapMemoryUsage();
		long metaspace = 0;
		long codeCache = 0;
		for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
			if (pool.getType() != MemoryType.NON_HEAP) {
				continue;
			}
			MemoryUsage usage = pool.getUsage();
			long used = usage == null ? 0 : Math.max(usage.getUsed(), 0);
			String name = pool.getName();
			if (name.equals("Metaspace")) {
				metaspace += used;
			}
			else if (name.startsWith("CodeHeap") || name.equals("CodeCache")) {
				codeCache += used;
			}
		}
		long direct = 0;
		for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
			direct += Math.max(pool.getMemoryUsed(), 0);
		}
		return new MemorySnapshot.Jvm(
				MemorySnapshot.bytesToMb(heap.getUsed()),
				MemorySnapshot.bytesToMb(heap.getCommitted()),
				MemorySnapshot.bytesToMb(memory.getNonHeapMemoryUsage().getCommitted()),
				MemorySnapshot.bytesToMb(metaspace),
				MemorySnapshot.bytesToMb(codeCache),
				MemorySnapshot.bytesToMb(direct),
				ManagementFactory.getThreadMXBean().getThreadCount());
	}

}
