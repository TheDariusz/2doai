package com.thedariusz.todoai.observability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class JvmMemoryProbeTest {

	@Test
	void readsNonNegativeFiguresFromTheRunningJvm() {
		MemorySnapshot.Jvm jvm = new JvmMemoryProbe().read();

		assertThat(jvm.heapUsed()).isNotNegative();
		assertThat(jvm.heapCommitted()).isPositive().isGreaterThanOrEqualTo(jvm.heapUsed());
		assertThat(jvm.nonHeapCommitted()).isPositive();
		assertThat(jvm.metaspaceUsed()).isPositive();
		assertThat(jvm.codeCacheUsed()).isNotNegative();
		assertThat(jvm.direct()).isNotNegative();
		assertThat(jvm.threads()).isPositive();
	}

}
