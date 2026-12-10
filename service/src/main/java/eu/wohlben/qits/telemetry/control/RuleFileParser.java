package eu.wohlben.qits.telemetry.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import eu.wohlben.qits.telemetry.rules.RuleDefinition;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads {@code .config/qits/observability.yml} (ticket qits-3215) into rule declarations, and the
 * one key of {@code deployments.yml} a rule needs ({@code application:}).
 *
 * <pre>
 * rules:
 *   - id: api-latency-p95                     # [a-z0-9-]+, unique in the file
 *     description: API p95 latency
 *     metric: http.server.request.duration
 *     where: { http.route: "/api/work" }     # optional exact attribute matches
 *     aggregation: p95
 *     window: 5m                              # 1m..24h
 *     warn: 0.5
 *     crit: 1.0
 *     direction: above                        # above (default) | below
 * </pre>
 *
 * <p><b>One bad rule does not cost the others.</b> A rule whose entry cannot be read — a threshold
 * that is not a number, an unknown aggregation, a window out of range, an id declared twice — is
 * answered with its error and becomes an INVALID rule; every other rule loads. A rule with no
 * usable {@code id} cannot be keyed and is left out, reported in {@link Parsed#problems()}. A file
 * that is not YAML, or whose {@code rules} is not a list, declares no rules and says why there.
 *
 * <p>Parsed into a Jackson tree, never bound to a class: nothing here needs a native-image
 * reflection registration. Plain Java ({@code RuleFileParserTest}).
 */
public final class RuleFileParser {

  private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

  private RuleFileParser() {}

  /** One declared rule: its definition as far as it reads, and why it is invalid (or null). */
  public record Declared(RuleDefinition definition, String error) {}

  /** The file's rules, in file order, and what could not become a rule at all. */
  public record Parsed(List<Declared> rules, List<String> problems) {}

  /** Parses an {@code observability.yml}; a null or blank text declares nothing. */
  public static Parsed parse(String text) {
    List<Declared> rules = new ArrayList<>();
    List<String> problems = new ArrayList<>();
    if (text == null || text.isBlank()) {
      return new Parsed(rules, problems);
    }
    JsonNode root;
    try {
      root = YAML.readTree(text);
    } catch (Exception e) {
      problems.add("observability.yml is not YAML: " + firstLine(e.getMessage()));
      return new Parsed(rules, problems);
    }
    if (root == null || root.isNull() || root.isMissingNode()) {
      return new Parsed(rules, problems);
    }
    JsonNode list = root.get("rules");
    if (!root.isObject() || list == null || list.isNull()) {
      if (!root.isObject()) {
        problems.add("observability.yml must be a mapping with a `rules` list");
      }
      return new Parsed(rules, problems);
    }
    if (!list.isArray()) {
      problems.add("`rules` must be a list");
      return new Parsed(rules, problems);
    }
    Map<String, Integer> seen = new LinkedHashMap<>();
    Set<String> duplicated = new HashSet<>();
    int index = 0;
    for (JsonNode entry : list) {
      index++;
      if (!entry.isObject()) {
        problems.add("rule #" + index + " is not a mapping");
        continue;
      }
      String id = text(entry.get("id"));
      if (id == null || !RuleDefinition.ID.matcher(id).matches()) {
        problems.add(
            "rule #" + index + " has no usable id (" + (id == null ? "none" : "`" + id + "`")
                + "; it must match [a-z0-9-]+)");
        continue;
      }
      if (seen.containsKey(id)) {
        duplicated.add(id);
        continue;
      }
      seen.put(id, rules.size());
      rules.add(declared(id, entry));
    }
    for (String id : duplicated) {
      int at = seen.get(id);
      rules.set(
          at,
          new Declared(rules.get(at).definition(), "id `" + id + "` is declared more than once"));
    }
    return new Parsed(List.copyOf(rules), List.copyOf(problems));
  }

  /**
   * {@code application:} of a {@code deployments.yml}, or null when the file does not name one (or
   * does not read): the name the repository deploys AS when it is not the released image's.
   */
  public static String application(String deploymentsYml) {
    if (deploymentsYml == null || deploymentsYml.isBlank()) {
      return null;
    }
    try {
      JsonNode root = YAML.readTree(deploymentsYml);
      String application = root == null ? null : text(root.get("application"));
      return application == null || application.isBlank() ? null : application.strip();
    } catch (Exception e) {
      return null;
    }
  }

  private static Declared declared(String id, JsonNode entry) {
    List<String> errors = new ArrayList<>();
    Map<String, String> where = new LinkedHashMap<>();
    JsonNode filter = entry.get("where");
    if (filter != null && !filter.isNull()) {
      if (filter.isObject()) {
        filter
            .properties()
            .forEach(
                e -> {
                  if (e.getValue().isValueNode() && !e.getValue().isNull()) {
                    where.put(e.getKey(), e.getValue().asText());
                  } else {
                    errors.add("where." + e.getKey() + " must be a single value");
                  }
                });
      } else {
        errors.add("where must be a mapping of attribute to value");
      }
    }
    Double warn = number(entry, "warn", errors);
    Double crit = number(entry, "crit", errors);
    RuleDefinition definition =
        new RuleDefinition(
            id,
            text(entry.get("description")),
            text(entry.get("metric")),
            where,
            text(entry.get("aggregation")),
            text(entry.get("window")),
            warn,
            crit,
            text(entry.get("direction")));
    String error = errors.isEmpty() ? definition.validate() : errors.getFirst();
    return new Declared(definition, error);
  }

  private static Double number(JsonNode entry, String field, List<String> errors) {
    JsonNode value = entry.get(field);
    if (value == null || value.isNull()) {
      return null;
    }
    if (value.isNumber()) {
      return value.asDouble();
    }
    if (value.isTextual()) {
      try {
        return Double.parseDouble(value.asText().strip());
      } catch (NumberFormatException e) {
        // reported below
      }
    }
    errors.add(field + " must be a number");
    return null;
  }

  private static String text(JsonNode node) {
    return node == null || node.isNull() || !node.isValueNode() ? null : node.asText();
  }

  private static String firstLine(String message) {
    if (message == null) {
      return "unreadable";
    }
    int newline = message.indexOf('\n');
    return newline < 0 ? message : message.substring(0, newline);
  }
}
