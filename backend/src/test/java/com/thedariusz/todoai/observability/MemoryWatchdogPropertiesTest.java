package com.thedariusz.todoai.observability;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link MemoryWatchdogProperties} defaults (nothing in {@code application.properties}: dev and tests
 * stay inert, prod switches it on in {@code fly.toml}) and the values it refuses at startup.
 */
class MemoryWatchdogPropertiesTest {

	@Test
	void isDisabledByDefaultWithTheBudgetDerivedDefaults() {
		bindingOf().run(context -> {
				assertThat(context).hasNotFailed();
				MemoryWatchdogProperties props = context.getBean(MemoryWatchdogProperties.class);
				assertThat(props.enabled()).isFalse();
				assertThat(props.floorMb()).as("(margin 20 + file working set 21) / 2, rounded down").isEqualTo(20);
				assertThat(props.psiFullThreshold()).isEqualTo(10.0);
				assertThat(props.consecutiveSamples()).isEqualTo(4);
				assertThat(props.sampleInterval()).isEqualTo(Duration.ofSeconds(30));
				assertThat(props.bootGrace()).isEqualTo(Duration.ofMinutes(10));
			});
	}

	@Test
	void bindsTheEnvironmentOverridesTheContainerCheckUses() {
		bindingOf("app.memory-watchdog.enabled=true", "app.memory-watchdog.floor-mb=100000",
				"app.memory-watchdog.psi-full-threshold=0", "app.memory-watchdog.boot-grace=5s",
				"app.memory-watchdog.sample-interval=1s")
			.run(context -> {
				MemoryWatchdogProperties props = context.getBean(MemoryWatchdogProperties.class);
				assertThat(props.enabled()).isTrue();
				assertThat(props.floorMb()).isEqualTo(100_000);
				assertThat(props.psiFullThreshold()).isZero();
				assertThat(props.bootGrace()).isEqualTo(Duration.ofSeconds(5));
				assertThat(props.sampleInterval()).isEqualTo(Duration.ofSeconds(1));
			});
	}

	@Test
	void rejectsANonPositiveFloor() {
		bindingOf("app.memory-watchdog.floor-mb=0")
			.run(context -> assertThat(context).hasFailed().getFailure().hasStackTraceContaining("floorMb"));
	}

	@Test
	void rejectsANonPositiveSampleCount() {
		bindingOf("app.memory-watchdog.consecutive-samples=0")
			.run(context -> assertThat(context).hasFailed()
				.getFailure()
				.hasStackTraceContaining("consecutiveSamples"));
	}

	@Test
	void rejectsANonPositiveSampleInterval() {
		bindingOf("app.memory-watchdog.sample-interval=0s")
			.run(context -> assertThat(context).hasFailed().getFailure().hasStackTraceContaining("sample-interval"));
	}

	@Test
	void rejectsANegativePressureThreshold() {
		bindingOf("app.memory-watchdog.psi-full-threshold=-1")
			.run(context -> assertThat(context).hasFailed()
				.getFailure()
				.hasStackTraceContaining("psiFullThreshold"));
	}

	private static ApplicationContextRunner bindingOf(String... overrides) {
		return new ApplicationContextRunner().withUserConfiguration(Config.class).withPropertyValues(overrides);
	}

	@Configuration
	@EnableConfigurationProperties(MemoryWatchdogProperties.class)
	static class Config {

	}

}
