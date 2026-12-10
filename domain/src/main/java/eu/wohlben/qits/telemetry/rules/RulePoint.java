package eu.wohlben.qits.telemetry.rules;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * One point of one series a rule reads, as {@code metric_rule_point} keeps it and as the evaluator
 * reads it. {@code sourceKey} is the buffer's bucket ({@code _service/<application>}), {@code
 * seriesKey} the buffer's series identity (metric name plus sorted attributes), {@code observedAt}
 * the point's own time cut to the microsecond. {@code value} is a number point's value (a
 * histogram's mean); {@code histogram} is non-null exactly for the two histogram types.
 */
public record RulePoint(
    String sourceKey,
    String seriesKey,
    Instant observedAt,
    String metric,
    Map<String, String> attributes,
    String type,
    String temporality,
    double value,
    Distribution histogram) {

  private static final ObjectMapper JSON = new ObjectMapper();

  public RulePoint {
    attributes =
        attributes == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(attributes));
  }

  /** Whether the series' attributes hold every entry of {@code where}. */
  public boolean matches(Map<String, String> where) {
    return attributes.entrySet().containsAll(where.entrySet());
  }

  /** Whether this is a cumulative series (a reset is then a restart, not a negative change). */
  public boolean cumulative() {
    return Aggregation.Types.CUMULATIVE.equals(temporality);
  }

  /** The attributes as the jsonb column holds them. */
  public String attributesJson() {
    ObjectNode node = JSON.createObjectNode();
    attributes.forEach(node::put);
    return node.toString();
  }

  /** {@link #attributesJson()}'s inverse. */
  public static Map<String, String> attributesFromJson(String json) {
    Map<String, String> out = new TreeMap<>();
    if (json == null || json.isBlank()) {
      return out;
    }
    try {
      JSON.readTree(json).properties().forEach(e -> out.put(e.getKey(), e.getValue().asText()));
    } catch (Exception e) {
      throw new IllegalArgumentException("not stored attributes: " + e.getMessage(), e);
    }
    return out;
  }
}
