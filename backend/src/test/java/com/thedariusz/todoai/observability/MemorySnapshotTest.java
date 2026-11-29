package com.thedariusz.todoai.observability;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MemorySnapshotTest {

	@Test
	void convertsBytesAndKilobytesToWholeMegabytesRoundingDown() {
		assertThat(MemorySnapshot.bytesToMb(5L * 1024 * 1024 - 1)).isEqualTo(4);
		assertThat(MemorySnapshot.bytesToMb(-1)).as("a pool that reports no usage").isZero();
		assertThat(MemorySnapshot.kbToMb(81920)).isEqualTo(80);
	}

}
