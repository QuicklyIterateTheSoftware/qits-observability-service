package eu.wohlben.qits.telemetry.rules.entity;

import eu.wohlben.qits.telemetry.rules.RuleState;
import eu.wohlben.qits.telemetry.rules.RuleTransition;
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

/**
 * A row of {@code metric_rule_transition} (V2): one state change of one rule. Served by {@code
 * getMetricRule} as its {@code transitions}. The foreign key to {@code metric_rule} is the
 * schema's (deleted with the rule), deliberately not a JPA relation.
 */
@Entity
@Table(name = "metric_rule_transition")
@IdClass(MetricRuleTransitionEntity.Key.class)
public class MetricRuleTransitionEntity {

  @Id
  @Column(name = "repository_id", columnDefinition = "text")
  public String repositoryId;

  @Id
  @Column(name = "rule_id", columnDefinition = "text")
  public String ruleId;

  @Id
  @Column(name = "at")
  public Instant at;

  @Enumerated(EnumType.STRING)
  @Column(name = "from_state", length = 16)
  public RuleState fromState;

  @Enumerated(EnumType.STRING)
  @Column(name = "to_state", nullable = false, length = 16)
  public RuleState toState;

  @Column(name = "value")
  public Double value;

  /** The change as the domain reads it; a row with no {@code from} is the rule's appearance. */
  public RuleTransition toTransition() {
    return new RuleTransition(
        repositoryId,
        null,
        null,
        ruleId,
        fromState,
        toState,
        value,
        at,
        fromState == null ? RuleTransition.Cause.APPEARED : RuleTransition.Cause.EVALUATED,
        null,
        null,
        null);
  }

  /** The composite key: one row per rule and instant. */
  public static class Key implements Serializable {
    public String repositoryId;
    public String ruleId;
    public Instant at;

    public Key() {}

    @Override
    public boolean equals(Object other) {
      return other instanceof Key key
          && Objects.equals(repositoryId, key.repositoryId)
          && Objects.equals(ruleId, key.ruleId)
          && Objects.equals(at, key.at);
    }

    @Override
    public int hashCode() {
      return Objects.hash(repositoryId, ruleId, at);
    }
  }
}
