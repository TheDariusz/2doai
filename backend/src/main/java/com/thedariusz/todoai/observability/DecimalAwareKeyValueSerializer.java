package com.thedariusz.todoai.observability;

import java.math.BigDecimal;

import com.github.loki4j.logback.json.JsonEventWriter;
import com.github.loki4j.logback.json.JsonFieldSerializer;

/**
 * Writes a {@code double} or {@code float} key-value pair as a JSON number. loki4j writes only
 * {@code Integer} and {@code Long} as numbers and quotes everything else, and a LogQL {@code unwrap}
 * of a quoted value fails per line — so {@code psi_full_avg60} on the heartbeat would never chart or
 * alert. A non-finite value has no JSON spelling and stays a string; every other type is loki4j's own
 * handling.
 */
public class DecimalAwareKeyValueSerializer implements JsonFieldSerializer<Object> {

	@Override
	public void writeField(JsonEventWriter writer, String fieldName, Object fieldValue) {
		if ((fieldValue instanceof Double || fieldValue instanceof Float)
				&& Double.isFinite(((Number) fieldValue).doubleValue())) {
			writer.writeRawJsonField(fieldName, new BigDecimal(fieldValue.toString()).toPlainString());
		}
		else {
			writer.writeObjectField(fieldName, fieldValue);
		}
	}

}
