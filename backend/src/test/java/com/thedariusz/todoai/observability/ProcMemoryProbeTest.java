package com.thedariusz.todoai.observability;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class ProcMemoryProbeTest {

	@TempDir
	Path proc;

	@Test
	void readsTheProcessAndMachineFiguresInWholeMegabytes() throws IOException {
		write("self/status", """
				Name:	java
				VmPeak:	 2000000 kB
				VmRSS:	  307200 kB
				RssAnon:	  256000 kB
				RssFile:	   51200 kB
				RssShmem:	       0 kB
				VmSwap:	   10240 kB
				Threads:	34
				""");
		write("meminfo", """
				MemTotal:         472064 kB
				MemFree:           20480 kB
				MemAvailable:      81920 kB
				SwapTotal:        524288 kB
				SwapFree:         503808 kB
				""");
		write("pressure/memory", """
				some avg10=1.50 avg60=0.75 avg300=0.10 total=12345
				full avg10=0.80 avg60=0.42 avg300=0.05 total=6789
				""");

		MemorySnapshot.Os os = new ProcMemoryProbe(proc).read();

		assertThat(os.rss()).hasValue(300);
		assertThat(os.rssAnon()).hasValue(250);
		assertThat(os.rssFile()).hasValue(50);
		assertThat(os.vmSwap()).hasValue(10);
		assertThat(os.memAvailable()).hasValue(80);
		assertThat(os.swapUsed()).hasValue(20);
		assertThat(os.psiFullAvg60()).hasValue(0.42);
	}

	@Test
	void absentFilesYieldEmptyValuesNotAnException() {
		MemorySnapshot.Os os = new ProcMemoryProbe(proc.resolve("nowhere")).read();

		assertThat(os).isEqualTo(MemorySnapshot.Os.UNAVAILABLE);
	}

	@Test
	void aMachineWithoutPsiStillReportsTheRest() throws IOException {
		write("meminfo", "MemAvailable:      81920 kB\n");

		MemorySnapshot.Os os = new ProcMemoryProbe(proc).read();

		assertThat(os.memAvailable()).hasValue(80);
		assertThat(os.psiFullAvg60()).isEmpty();
		assertThat(os.swapUsed()).as("no SwapTotal line").isEmpty();
	}

	@Test
	void malformedLinesAreSkipped() throws IOException {
		write("self/status", """
				VmRSS:	lots kB
				RssAnon:
				RssFile:	   51200 kB
				""");
		write("meminfo", "MemAvailable 81920\n");
		write("pressure/memory", "full avg10=0.80 avg60=x avg300=0.05 total=6789\n");

		MemorySnapshot.Os os = new ProcMemoryProbe(proc).read();

		assertThat(os.rss()).isEmpty();
		assertThat(os.rssAnon()).isEmpty();
		assertThat(os.rssFile()).hasValue(50);
		assertThat(os.memAvailable()).isEmpty();
		assertThat(os.psiFullAvg60()).isEmpty();
	}

	private void write(String relative, String content) throws IOException {
		Path file = proc.resolve(relative);
		Files.createDirectories(file.getParent());
		Files.writeString(file, content);
	}

}
