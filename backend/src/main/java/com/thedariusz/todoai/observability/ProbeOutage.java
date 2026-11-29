package com.thedariusz.todoai.observability;

import org.slf4j.Logger;

/**
 * Makes a failing memory probe visible without flooding the log: one WARN when the probe starts
 * failing, then silence until it has read successfully again. A probe that breaks for good (a JDK or
 * kernel change) leaves its figures out of every line from then on; this WARN is the one place that
 * says why, so an alert gone quiet for lack of data can be traced to its cause.
 *
 * <p>Not thread-safe: each owner calls it from its own {@code @Scheduled} method, which Spring never
 * runs concurrently with itself.
 */
final class ProbeOutage {

	private final Logger log;

	private final String probe;

	private boolean ongoing;

	ProbeOutage(Logger log, String probe) {
		this.log = log;
		this.probe = probe;
	}

	void failed(RuntimeException e) {
		if (!ongoing) {
			ongoing = true;
			log.warn("{} failed; its figures are left out until it recovers: {}", probe, e.toString());
		}
	}

	void recovered() {
		ongoing = false;
	}

}
