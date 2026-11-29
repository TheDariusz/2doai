package com.thedariusz.todoai.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;
import com.github.loki4j.logback.Loki4jAppender;
import com.thedariusz.todoai.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Outside the {@code prod} profile nothing may talk to Loki: CI and every {@code @SpringBootTest}
 * run with the console appender only, so no test run ever pushes a line to Grafana Cloud.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LoggingProfileTest {

	@Test
	void noLokiAppenderIsAttachedOutsideTheProdProfile() {
		Logger root = ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger(Logger.ROOT_LOGGER_NAME);

		assertThat(root.iteratorForAppenders()).toIterable()
			.isNotEmpty()
			.noneMatch(Loki4jAppender.class::isInstance);
	}

	@Test
	void consoleLinesCarryTheirKeyValuePairs() {
		// `fly logs` is the fallback when Loki is unreachable; without the pairs a heartbeat there is
		// just the word "heartbeat", with none of its memory figures.
		LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
		Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
		@SuppressWarnings("unchecked")
		ConsoleAppender<ILoggingEvent> console = (ConsoleAppender<ILoggingEvent>) root.getAppender("CONSOLE");
		@SuppressWarnings("unchecked")
		LayoutWrappingEncoder<ILoggingEvent> encoder = (LayoutWrappingEncoder<ILoggingEvent>) console.getEncoder();

		LoggingEvent withPairs = new LoggingEvent(Heartbeat.class.getName(), root, Level.INFO, "heartbeat", null, null);
		withPairs.addKeyValuePair(new KeyValuePair("event", "heartbeat"));
		withPairs.addKeyValuePair(new KeyValuePair("mem_available_mb", 80L));
		LoggingEvent withoutPairs = new LoggingEvent(Heartbeat.class.getName(), root, Level.INFO, "plain", null, null);

		assertThat(plain(encoder.getLayout().doLayout(withPairs)))
			.contains(": heartbeat event=\"heartbeat\" mem_available_mb=\"80\"");
		assertThat(plain(encoder.getLayout().doLayout(withoutPairs))).endsWith(": plain" + System.lineSeparator());
	}

	/** The line without ANSI colour codes, which %clr emits when the console is detected as a terminal. */
	private static String plain(String line) {
		return line.replaceAll("\u001B\\[[;\\d]*m", "");
	}

}
