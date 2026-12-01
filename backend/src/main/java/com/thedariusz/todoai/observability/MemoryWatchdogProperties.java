package com.thedariusz.todoai.observability;

import java.time.Duration;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * When {@link MemoryWatchdog} restarts the app. The defaults are the production values; nothing sets
 * them in {@code application.properties}, and only {@code fly.toml} switches the watchdog on
 * ({@code APP_MEMORY_WATCHDOG_ENABLED}), so dev and tests stay inert. Validated at startup because the
 * values are read on a background thread hours later, where a bad one would fail unseen.
 *
 * @param enabled the kill switch; off unless the environment turns it on
 * @param floorMb {@code MemAvailable} below this is low. The default 20 is the DEV-65 memory budget's
 *        (safety margin 20 + JVM file working set 21) / 2, rounded down — derived from the budget
 *        ({@code context/changes/prod-memory-oom/measurements.md}, "Revised budget"), not from a
 *        steady-state reading
 * @param psiFullThreshold the {@code full avg60} pressure, in percent, at or above which low memory is
 *        real pressure. Once swap exists, low {@code MemAvailable} alone is not: idle pages paged out
 *        leave it low on a healthy machine, and a needless restart spends one of Fly's retries. Zero
 *        makes any low reading a breach (the container check uses it)
 * @param consecutiveSamples how many breaching samples in a row trigger the restart
 * @param sampleInterval time between samples
 * @param bootGrace how long after the app is ready the watchdog stays its hand, so a floor breached at
 *        startup cannot spend all ten of Fly's restart retries and leave the machine down
 */
@ConfigurationProperties(prefix = "app.memory-watchdog")
@Validated
public record MemoryWatchdogProperties(@DefaultValue("false") boolean enabled, @DefaultValue("20") @Positive long floorMb,
		@DefaultValue("10.0") @PositiveOrZero double psiFullThreshold,
		@DefaultValue("4") @Positive int consecutiveSamples, @DefaultValue("30s") @NotNull Duration sampleInterval,
		@DefaultValue("10m") @NotNull Duration bootGrace) {

	@AssertTrue(message = "sample-interval must be positive")
	boolean isAPositiveSampleInterval() {
		return sampleInterval == null || sampleInterval.isPositive();
	}

	@AssertTrue(message = "boot-grace must not be negative")
	boolean isANonNegativeBootGrace() {
		return bootGrace == null || !bootGrace.isNegative();
	}

}
