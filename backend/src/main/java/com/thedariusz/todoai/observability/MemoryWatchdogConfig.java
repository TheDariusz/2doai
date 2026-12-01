package com.thedariusz.todoai.observability;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Binds {@link MemoryWatchdogProperties}, as {@code ReminderConfig} binds the reminder's. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MemoryWatchdogProperties.class)
class MemoryWatchdogConfig {

}
