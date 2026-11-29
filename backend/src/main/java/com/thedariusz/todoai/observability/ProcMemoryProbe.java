package com.thedariusz.todoai.observability;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the OS half of a {@link MemorySnapshot} from Linux {@code /proc}: {@code self/status} for the
 * process, {@code meminfo} for the machine, {@code pressure/memory} for stall time. Never throws: an
 * absent file or a line it cannot read leaves that figure empty. The root is a constructor argument
 * so tests point it at a fixture tree.
 */
class ProcMemoryProbe {

	/** {@code VmRSS:	  307200 kB} — the format of both {@code status} and {@code meminfo}. */
	private static final Pattern KB_LINE = Pattern.compile("^(\\w+):\\s+(\\d+) kB$");

	private static final Pattern PSI_FULL_AVG60 = Pattern.compile("^full\\b.*\\bavg60=(\\d+(?:\\.\\d+)?)\\b");

	private final Path root;

	ProcMemoryProbe(Path root) {
		this.root = root;
	}

	MemorySnapshot.Os read() {
		Map<String, Long> status = kilobytes(root.resolve("self/status"));
		Map<String, Long> meminfo = kilobytes(root.resolve("meminfo"));
		OptionalLong swapUsed = meminfo.containsKey("SwapTotal") && meminfo.containsKey("SwapFree")
				? OptionalLong.of(MemorySnapshot.kbToMb(meminfo.get("SwapTotal") - meminfo.get("SwapFree")))
				: OptionalLong.empty();
		return new MemorySnapshot.Os(mb(status, "VmRSS"), mb(status, "RssAnon"), mb(status, "RssFile"),
				mb(status, "VmSwap"), mb(meminfo, "MemAvailable"), swapUsed, psiFullAvg60());
	}

	private OptionalDouble psiFullAvg60() {
		for (String line : lines(root.resolve("pressure/memory"))) {
			Matcher matcher = PSI_FULL_AVG60.matcher(line);
			if (matcher.find()) {
				return OptionalDouble.of(Double.parseDouble(matcher.group(1)));
			}
		}
		return OptionalDouble.empty();
	}

	private static OptionalLong mb(Map<String, Long> kilobytes, String key) {
		Long value = kilobytes.get(key);
		return value == null ? OptionalLong.empty() : OptionalLong.of(MemorySnapshot.kbToMb(value));
	}

	private static Map<String, Long> kilobytes(Path file) {
		Map<String, Long> values = new HashMap<>();
		for (String line : lines(file)) {
			Matcher matcher = KB_LINE.matcher(line.strip());
			if (matcher.matches()) {
				values.put(matcher.group(1), Long.parseLong(matcher.group(2)));
			}
		}
		return values;
	}

	private static List<String> lines(Path file) {
		try {
			return Files.readAllLines(file);
		}
		catch (IOException | UncheckedIOException | SecurityException e) {
			return List.of();
		}
	}

}
