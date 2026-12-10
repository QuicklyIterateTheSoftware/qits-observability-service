package eu.wohlben.qits.telemetry.rules;

import java.time.Instant;

/**
 * A stored metric rule ({@code metric_rule}): where it was declared, what it says and what it last
 * evaluated to. {@code application} is whose {@code _service/<application>} bucket it reads, null
 * when the repository deploys nothing. {@code error} is why the definition is INVALID (null when it
 * is valid); {@code note} the last evaluation's remark. {@code openIssue} is the qualified id of the
 * work ISSUE opened for it (ticket qits-3215, pass 5), null when none is open.
 */
public record MetricRule(
    String repositoryId,
    String ruleId,
    String projectId,
    String repoName,
    String application,
    String version,
    String commitSha,
    RuleDefinition definition,
    String error,
    String note,
    RuleState state,
    Instant stateSince,
    Double lastValue,
    boolean warmingUp,
    Instant coveredFrom,
    String openIssue,
    Instant updatedAt) {

  /** The bucket this rule reads, or null when the repository deploys nothing. */
  public String sourceKey() {
    return application == null ? null : RuleSource.sourceKeyOf(application);
  }

  /** Whether the rule is evaluated at all: valid, and its repository deploys something. */
  public boolean live() {
    return error == null && application != null;
  }
}
