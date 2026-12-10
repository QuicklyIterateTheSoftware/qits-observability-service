package eu.wohlben.qits.telemetry.dto;

import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.RuleDefinition;
import java.time.Instant;
import java.util.Map;

/**
 * One metric rule on the wire ({@code listMetricRules}, {@code getMetricRule}; ticket qits-3215).
 *
 * <p>Where it comes from: {@code repositoryId} / {@code projectId} / {@code repoName}, the {@code
 * version} and {@code commitSha} its file was read at, and the {@code application} whose {@code
 * _service/<application>} telemetry it reads (null: the repository deploys nothing). What it says,
 * as the file spelled it: {@code ruleId}, {@code description}, {@code metric}, {@code where},
 * {@code aggregation}, {@code window} (e.g. {@code 5m}), {@code warn}, {@code crit} and {@code
 * direction} ({@code above} when the file left it out). What it last evaluated to: {@code state}
 * ({@code OK | WARN | CRIT | NO_DATA | INVALID}) {@code since} when, the {@code value} judged (null
 * without one), {@code warmingUp} with the {@code coveredFrom} instant the data reaches back to,
 * {@code error} (why the definition is INVALID) and {@code note} (the last evaluation's remark, e.g.
 * {@code repository deploys nothing}). {@code openIssue} is the work ISSUE opened for it, null when
 * none is.
 */
public record MetricRuleDto(
    String repositoryId,
    String projectId,
    String repoName,
    String application,
    String ruleId,
    String description,
    String metric,
    Map<String, String> where,
    String aggregation,
    String window,
    Double warn,
    Double crit,
    String direction,
    String state,
    Instant since,
    Double value,
    boolean warmingUp,
    Instant coveredFrom,
    String error,
    String note,
    String version,
    String commitSha,
    String openIssue) {

  public static MetricRuleDto of(MetricRule rule) {
    RuleDefinition d = rule.definition();
    return new MetricRuleDto(
        rule.repositoryId(),
        rule.projectId(),
        rule.repoName(),
        rule.application(),
        rule.ruleId(),
        d.description(),
        d.metric(),
        d.where(),
        d.aggregation(),
        d.window(),
        d.warn(),
        d.crit(),
        d.direction() == null || d.direction().isBlank() ? "above" : d.direction(),
        rule.state().name(),
        rule.stateSince(),
        rule.lastValue(),
        rule.warmingUp(),
        rule.coveredFrom(),
        rule.error(),
        rule.note(),
        rule.version(),
        rule.commitSha(),
        rule.openIssue());
  }
}
