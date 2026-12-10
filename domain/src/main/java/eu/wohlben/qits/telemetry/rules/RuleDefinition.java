package eu.wohlben.qits.telemetry.rules;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One rule as {@code .config/qits/observability.yml} declares it (ticket qits-3215), kept as the
 * file spelled it: {@code aggregation}, {@code window} and {@code direction} are the raw text, so a
 * rule that cannot be evaluated is still shown as it was written. {@link #validate()} says what is
 * wrong with it; the typed accessors answer null where the text does not read.
 *
 * <p>{@code where} is the exact-match attribute filter (empty: every series of the metric, merged).
 * {@code warn} and {@code crit} are thresholds in the metric's unit; at least one is required.
 */
public record RuleDefinition(
    String id,
    String description,
    String metric,
    Map<String, String> where,
    String aggregation,
    String window,
    Double warn,
    Double crit,
    String direction) {

  /** {@code [a-z0-9-]+}, at most 63 characters. */
  public static final Pattern ID = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,62})$");

  public static final Duration MIN_WINDOW = Duration.ofMinutes(1);
  public static final Duration MAX_WINDOW = Duration.ofHours(24);

  private static final Pattern WINDOW = Pattern.compile("^(\\d{1,5})([smhd])$");

  private static final ObjectMapper JSON = new ObjectMapper();

  public RuleDefinition {
    where = where == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(where));
  }

  /** The aggregation the text names, or null. */
  public Aggregation aggregationKind() {
    return Aggregation.parse(aggregation);
  }

  /** The direction the text names; {@code above} when absent, null when unreadable. */
  public Direction directionKind() {
    return direction == null || direction.isBlank() ? Direction.ABOVE : Direction.parse(direction);
  }

  /** The window the text names, or null. */
  public Duration windowDuration() {
    return parseWindow(window);
  }

  /** {@code 90s}, {@code 5m}, {@code 1h}, {@code 1d}; null for anything else. */
  public static Duration parseWindow(String text) {
    if (text == null) {
      return null;
    }
    Matcher m = WINDOW.matcher(text.strip());
    if (!m.matches()) {
      return null;
    }
    long n = Long.parseLong(m.group(1));
    return switch (m.group(2)) {
      case "s" -> Duration.ofSeconds(n);
      case "m" -> Duration.ofMinutes(n);
      case "h" -> Duration.ofHours(n);
      default -> Duration.ofDays(n);
    };
  }

  /**
   * What makes this definition impossible to evaluate, as one line for a person, or null when it
   * is valid. Whether the aggregation fits the series' type is only known once data arrives, so
   * the evaluator checks that.
   */
  public String validate() {
    if (id == null || !ID.matcher(id).matches()) {
      return "id must match [a-z0-9-]+ (at most 63 characters)";
    }
    if (metric == null || metric.isBlank()) {
      return "metric is required";
    }
    if (aggregation == null || aggregation.isBlank()) {
      return "aggregation is required";
    }
    if (aggregationKind() == null) {
      return "unknown aggregation `"
          + aggregation
          + "` (avg, min, max, last, rate, increase, count, p50, p90, p95, p99)";
    }
    if (window == null || window.isBlank()) {
      return "window is required";
    }
    Duration duration = windowDuration();
    if (duration == null) {
      return "window `" + window + "` does not read as a duration such as 30s, 5m or 1h";
    }
    if (duration.compareTo(MIN_WINDOW) < 0 || duration.compareTo(MAX_WINDOW) > 0) {
      return "window must be between 1m and 24h";
    }
    if (directionKind() == null) {
      return "direction must be above or below";
    }
    if (warn == null && crit == null) {
      return "at least one of warn and crit is required";
    }
    if (warn != null && crit != null) {
      boolean above = directionKind() == Direction.ABOVE;
      if (above ? warn > crit : warn < crit) {
        return "warn must not be beyond crit for direction " + directionKind().wire();
      }
    }
    return null;
  }

  /** The definition as the {@code metric_rule.definition} jsonb holds it. */
  public String toJson() {
    ObjectNode node = JSON.createObjectNode();
    node.put("id", id);
    putText(node, "description", description);
    putText(node, "metric", metric);
    ObjectNode filter = node.putObject("where");
    where.forEach(filter::put);
    putText(node, "aggregation", aggregation);
    putText(node, "window", window);
    if (warn != null) {
      node.put("warn", warn);
    }
    if (crit != null) {
      node.put("crit", crit);
    }
    putText(node, "direction", direction);
    return node.toString();
  }

  /** {@link #toJson()}'s inverse. */
  public static RuleDefinition fromJson(String json) {
    JsonNode node;
    try {
      node = JSON.readTree(json);
    } catch (Exception e) {
      throw new IllegalArgumentException("not a stored rule definition: " + e.getMessage(), e);
    }
    Map<String, String> where = new TreeMap<>();
    node.path("where").properties().forEach(e -> where.put(e.getKey(), e.getValue().asText()));
    return new RuleDefinition(
        text(node, "id"),
        text(node, "description"),
        text(node, "metric"),
        where,
        text(node, "aggregation"),
        text(node, "window"),
        number(node, "warn"),
        number(node, "crit"),
        text(node, "direction"));
  }

  private static void putText(ObjectNode node, String field, String value) {
    if (value != null) {
      node.put(field, value);
    }
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || value.isNull() ? null : value.asText();
  }

  private static Double number(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || !value.isNumber() ? null : value.asDouble();
  }
}
