package eu.wohlben.qits.telemetry.rules;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;

/**
 * A histogram point's distribution as a rule keeps it ({@code metric_rule_point.histogram}): the
 * service's {@code HistogramData}, flattened so the domain needs nothing from the web module.
 *
 * <p>Explicit ({@code HISTOGRAM}): {@code bounds} and {@code counts} (one longer than the bounds).
 * Exponential ({@code EXPONENTIAL_HISTOGRAM}): {@code scale}, {@code zeroCount} and the positive /
 * negative {@code offset} + {@code counts}. The other shape's parts are null. {@code sum}, {@code
 * min} and {@code max} are null when the producer left them out.
 */
public record Distribution(
    long count,
    Double sum,
    Double min,
    Double max,
    List<Double> bounds,
    List<Long> counts,
    Integer scale,
    Long zeroCount,
    Integer positiveOffset,
    List<Long> positiveCounts,
    Integer negativeOffset,
    List<Long> negativeCounts) {

  private static final ObjectMapper JSON = new ObjectMapper();

  /** An explicit-bounds distribution. */
  public static Distribution explicit(
      long count, Double sum, Double min, Double max, List<Double> bounds, List<Long> counts) {
    return new Distribution(
        count, sum, min, max, List.copyOf(bounds), List.copyOf(counts), null, null, null, null,
        null, null);
  }

  /** An exponential distribution. */
  public static Distribution exponential(
      long count,
      Double sum,
      Double min,
      Double max,
      int scale,
      long zeroCount,
      int positiveOffset,
      List<Long> positiveCounts,
      int negativeOffset,
      List<Long> negativeCounts) {
    return new Distribution(
        count,
        sum,
        min,
        max,
        null,
        null,
        scale,
        zeroCount,
        positiveOffset,
        List.copyOf(positiveCounts),
        negativeOffset,
        List.copyOf(negativeCounts));
  }

  /** Whether this is the exponential shape. */
  public boolean exponential() {
    return scale != null;
  }

  /** The jsonb form, written as a tree (no reflection). */
  public String toJson() {
    ObjectNode node = JSON.createObjectNode();
    node.put("count", count);
    if (sum != null) {
      node.put("sum", sum);
    }
    if (min != null) {
      node.put("min", min);
    }
    if (max != null) {
      node.put("max", max);
    }
    if (bounds != null) {
      ArrayNode array = node.putArray("bounds");
      bounds.forEach(array::add);
    }
    if (counts != null) {
      ArrayNode array = node.putArray("counts");
      counts.forEach(array::add);
    }
    if (scale != null) {
      node.put("scale", scale);
      node.put("zeroCount", zeroCount == null ? 0L : zeroCount);
      node.put("positiveOffset", positiveOffset == null ? 0 : positiveOffset);
      ArrayNode positive = node.putArray("positiveCounts");
      (positiveCounts == null ? List.<Long>of() : positiveCounts).forEach(positive::add);
      node.put("negativeOffset", negativeOffset == null ? 0 : negativeOffset);
      ArrayNode negative = node.putArray("negativeCounts");
      (negativeCounts == null ? List.<Long>of() : negativeCounts).forEach(negative::add);
    }
    return node.toString();
  }

  /** {@link #toJson()}'s inverse; null for a null or blank text. */
  public static Distribution fromJson(String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    JsonNode node;
    try {
      node = JSON.readTree(json);
    } catch (Exception e) {
      throw new IllegalArgumentException("not a stored distribution: " + e.getMessage(), e);
    }
    return new Distribution(
        node.path("count").asLong(),
        number(node, "sum"),
        number(node, "min"),
        number(node, "max"),
        node.has("bounds") ? doubles(node.get("bounds")) : null,
        node.has("counts") ? longs(node.get("counts")) : null,
        node.has("scale") ? node.get("scale").asInt() : null,
        node.has("scale") ? node.path("zeroCount").asLong() : null,
        node.has("scale") ? node.path("positiveOffset").asInt() : null,
        node.has("scale") ? longs(node.path("positiveCounts")) : null,
        node.has("scale") ? node.path("negativeOffset").asInt() : null,
        node.has("scale") ? longs(node.path("negativeCounts")) : null);
  }

  private static Double number(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || !value.isNumber() ? null : value.asDouble();
  }

  private static List<Double> doubles(JsonNode array) {
    List<Double> out = new ArrayList<>();
    array.forEach(v -> out.add(v.asDouble()));
    return List.copyOf(out);
  }

  private static List<Long> longs(JsonNode array) {
    List<Long> out = new ArrayList<>();
    array.forEach(v -> out.add(v.asLong()));
    return List.copyOf(out);
  }
}
