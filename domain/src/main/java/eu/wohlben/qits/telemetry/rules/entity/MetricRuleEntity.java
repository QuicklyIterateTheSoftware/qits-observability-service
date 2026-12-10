package eu.wohlben.qits.telemetry.rules.entity;

import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.RuleDefinition;
import eu.wohlben.qits.telemetry.rules.RuleState;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import org.hibernate.annotations.ColumnTransformer;

/**
 * A row of {@code metric_rule} (V2). The store converts it to and from {@link MetricRule}, which is
 * what the evaluator and the doors see. Served by {@code listMetricRules} and {@code
 * getMetricRule}.
 */
@Entity
@Table(name = "metric_rule")
@IdClass(MetricRuleEntity.Key.class)
public class MetricRuleEntity {

  @Id
  @Column(name = "repository_id", columnDefinition = "text")
  public String repositoryId;

  @Id
  @Column(name = "rule_id", columnDefinition = "text")
  public String ruleId;

  @Column(name = "project_id", nullable = false, columnDefinition = "text")
  public String projectId;

  @Column(name = "repo_name", nullable = false, columnDefinition = "text")
  public String repoName;

  @Column(name = "application", columnDefinition = "text")
  public String application;

  @Column(name = "version", nullable = false, columnDefinition = "text")
  public String version;

  @Column(name = "commit_sha", columnDefinition = "text")
  public String commitSha;

  /** {@link RuleDefinition#toJson()}; jsonb in the table, text here. */
  @Column(name = "definition", nullable = false, columnDefinition = "jsonb")
  @ColumnTransformer(write = "?::jsonb")
  public String definition;

  @Column(name = "error", columnDefinition = "text")
  public String error;

  @Column(name = "note", columnDefinition = "text")
  public String note;

  @Enumerated(EnumType.STRING)
  @Column(name = "state", nullable = false, length = 16)
  public RuleState state;

  @Column(name = "state_since", nullable = false)
  public Instant stateSince;

  @Column(name = "last_value")
  public Double lastValue;

  @Column(name = "warming_up", nullable = false)
  public boolean warmingUp;

  @Column(name = "covered_from")
  public Instant coveredFrom;

  @Column(name = "open_issue", columnDefinition = "text")
  public String openIssue;

  @Column(name = "updated_at", nullable = false)
  public Instant updatedAt;

  public MetricRule toRule() {
    return new MetricRule(
        repositoryId,
        ruleId,
        projectId,
        repoName,
        application,
        version,
        commitSha,
        RuleDefinition.fromJson(definition),
        error,
        note,
        state,
        stateSince,
        lastValue,
        warmingUp,
        coveredFrom,
        openIssue,
        updatedAt);
  }

  public void assign(MetricRule rule) {
    repositoryId = rule.repositoryId();
    ruleId = rule.ruleId();
    projectId = rule.projectId();
    repoName = rule.repoName();
    application = rule.application();
    version = rule.version();
    commitSha = rule.commitSha();
    definition = rule.definition().toJson();
    error = rule.error();
    note = rule.note();
    state = rule.state();
    stateSince = rule.stateSince();
    lastValue = rule.lastValue();
    warmingUp = rule.warmingUp();
    coveredFrom = rule.coveredFrom();
    openIssue = rule.openIssue();
    updatedAt = rule.updatedAt();
  }

  /** The composite key: one row per repository and rule id. */
  public static class Key implements Serializable {
    public String repositoryId;
    public String ruleId;

    public Key() {}

    public Key(String repositoryId, String ruleId) {
      this.repositoryId = repositoryId;
      this.ruleId = ruleId;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Key key
          && Objects.equals(repositoryId, key.repositoryId)
          && Objects.equals(ruleId, key.ruleId);
    }

    @Override
    public int hashCode() {
      return Objects.hash(repositoryId, ruleId);
    }
  }
}
