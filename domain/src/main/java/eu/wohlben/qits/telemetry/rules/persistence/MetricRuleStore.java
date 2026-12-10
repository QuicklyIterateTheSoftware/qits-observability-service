package eu.wohlben.qits.telemetry.rules.persistence;

import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.MetricRules;
import eu.wohlben.qits.telemetry.rules.RuleDefinition;
import eu.wohlben.qits.telemetry.rules.RuleEvaluation;
import eu.wohlben.qits.telemetry.rules.RulePoint;
import eu.wohlben.qits.telemetry.rules.RuleSource;
import eu.wohlben.qits.telemetry.rules.RuleState;
import eu.wohlben.qits.telemetry.rules.RuleTransition;
import eu.wohlben.qits.telemetry.rules.entity.MetricRuleEntity;
import eu.wohlben.qits.telemetry.rules.entity.MetricRulePointEntity;
import eu.wohlben.qits.telemetry.rules.entity.MetricRuleSourceEntity;
import eu.wohlben.qits.telemetry.rules.entity.MetricRuleTransitionEntity;
import io.quarkus.arc.InjectableInstance;
import io.quarkus.hibernate.orm.PersistenceUnit;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.TypedQuery;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The metric rules in the {@code observability} database (ticket qits-3215): the four tables of
 * {@code V2__metric_rules.sql}, read and written through the {@code observability} persistence unit.
 *
 * <p>Like {@code ErrorIssueStore}, the unit may be inactive ({@code %dev}): {@link #active()} says
 * which case this process is in and every other method requires it, which is why the entity
 * manager is an {@link InjectableInstance}.
 *
 * <p>Every method is {@code @Transactional} and joins a caller's transaction. Instants are cut to
 * the microsecond before they are stored, because that is what {@code timestamptz} keeps.
 */
@ApplicationScoped
public class MetricRuleStore {

  private static final String INSERT_POINT =
      "INSERT INTO metric_rule_point (source_key, series_key, observed_at, metric, attributes,"
          + " metric_type, temporality, value, histogram)"
          + " VALUES (?1, ?2, ?3, ?4, CAST(?5 AS jsonb), ?6, ?7, ?8, CAST(?9 AS jsonb))"
          + " ON CONFLICT (source_key, series_key, observed_at) DO NOTHING";

  @Inject
  @PersistenceUnit("observability")
  InjectableInstance<EntityManager> entityManager;

  /** An instant as {@code timestamptz} keeps it: to the microsecond. */
  public static Instant stored(Instant instant) {
    return instant == null ? null : instant.truncatedTo(ChronoUnit.MICROS);
  }

  /** Whether this process has a rules database ({@code false} under {@code %dev}). */
  public boolean active() {
    return entityManager.getHandle().getBean().isActive();
  }

  private EntityManager em() {
    return entityManager.getActive();
  }

  // --- releases --------------------------------------------------------------------------------

  /** The release this repository's rules were last read at, if any was. */
  @Transactional
  public Optional<RuleSource> source(String repositoryId) {
    return Optional.ofNullable(em().find(MetricRuleSourceEntity.class, repositoryId))
        .map(MetricRuleSourceEntity::toSource);
  }

  /**
   * Replaces the repository's rule set with {@code declared} as a whole, and records {@code
   * source} as the release it was read at. A rule id already held keeps its state, its history and
   * its open issue; a new one appears (INVALID when its definition is, NO_DATA otherwise until it
   * is evaluated); one the release no longer declares is deleted with its transitions. Answers the
   * appearances and the removals, removals carrying the rule's last state and open issue.
   *
   * <p>{@code declared} rules are taken for their declaration only: repository, rule id, project,
   * repo name, application, version, commit, definition and error. Their state fields are ignored.
   */
  @Transactional
  public List<RuleTransition> replace(RuleSource source, List<MetricRule> declared, Instant now) {
    EntityManager em = em();
    Instant at = stored(now);
    MetricRuleSourceEntity sourceRow =
        em.find(
            MetricRuleSourceEntity.class, source.repositoryId(), LockModeType.PESSIMISTIC_WRITE);
    if (sourceRow == null) {
      sourceRow = new MetricRuleSourceEntity();
      sourceRow.assign(source);
      em.persist(sourceRow);
      em.flush();
    } else {
      sourceRow.assign(source);
    }

    Map<String, MetricRuleEntity> held = new LinkedHashMap<>();
    for (MetricRuleEntity row : rowsOf(source.repositoryId())) {
      held.put(row.ruleId, row);
    }
    List<RuleTransition> transitions = new ArrayList<>();
    List<MetricRule> ordered =
        declared.stream().sorted(Comparator.comparing(MetricRule::ruleId)).toList();
    for (MetricRule rule : ordered) {
      MetricRuleEntity row = held.remove(rule.ruleId());
      RuleState first = initialState(rule);
      String note = initialNote(rule);
      if (row == null) {
        row = new MetricRuleEntity();
        row.assign(
            new MetricRule(
                source.repositoryId(),
                rule.ruleId(),
                source.projectId(),
                source.repoName(),
                rule.application(),
                source.version(),
                source.commitSha(),
                rule.definition(),
                rule.error(),
                note,
                first,
                at,
                null,
                false,
                null,
                null,
                at));
        em.persist(row);
        em.flush();
        writeTransition(em, row, null, first, null, at);
        transitions.add(transition(row, null, first, null, at, RuleTransition.Cause.APPEARED));
        continue;
      }
      MetricRule before = row.toRule();
      row.projectId = source.projectId();
      row.repoName = source.repoName();
      row.application = rule.application();
      row.version = source.version();
      row.commitSha = source.commitSha();
      row.definition = rule.definition().toJson();
      row.error = rule.error();
      row.updatedAt = at;
      // A definition that became INVALID, or a repository that stopped deploying, changes the
      // state now; anything else waits for the next evaluation, which judges the new definition.
      RuleState next = before.state();
      if (rule.error() != null || rule.application() == null) {
        next = first;
        row.note = note;
      } else if (before.state() == RuleState.INVALID || before.application() == null) {
        next = RuleState.NO_DATA;
        row.note = note;
      }
      if (next != before.state()) {
        row.state = next;
        row.stateSince = at;
        row.lastValue = null;
        row.warmingUp = false;
        row.coveredFrom = null;
        Instant when = writeTransition(em, row, before.state(), next, null, at);
        transitions.add(
            transition(row, before.state(), next, null, when, RuleTransition.Cause.EVALUATED));
      }
    }
    for (MetricRuleEntity gone : held.values()) {
      transitions.add(
          new RuleTransition(
              gone.repositoryId,
              gone.projectId,
              gone.repoName,
              gone.ruleId,
              gone.state,
              null,
              gone.lastValue,
              at,
              RuleTransition.Cause.REMOVED,
              source.version(),
              gone.openIssue,
              descriptionOf(gone)));
      em.remove(gone);
    }
    return transitions;
  }

  /** Points the repository's application at a new name, its rules with it (a docker release). */
  @Transactional
  public void renameApplication(String repositoryId, String application, Instant now) {
    EntityManager em = em();
    MetricRuleSourceEntity source =
        em.find(MetricRuleSourceEntity.class, repositoryId, LockModeType.PESSIMISTIC_WRITE);
    if (source == null || !source.deploys) {
      return;
    }
    source.application = application;
    for (MetricRuleEntity row : rowsOf(repositoryId)) {
      row.application = application;
      row.updatedAt = stored(now);
    }
  }

  private static RuleState initialState(MetricRule rule) {
    if (rule.error() != null) {
      return RuleState.INVALID;
    }
    return RuleState.NO_DATA;
  }

  private static String initialNote(MetricRule rule) {
    if (rule.error() != null) {
      return rule.error();
    }
    if (rule.application() == null) {
      return MetricRules.DEPLOYS_NOTHING;
    }
    return MetricRules.NOT_EVALUATED;
  }

  private List<MetricRuleEntity> rowsOf(String repositoryId) {
    return em()
        .createQuery(
            "select r from MetricRuleEntity r where r.repositoryId = :repositoryId"
                + " order by r.ruleId",
            MetricRuleEntity.class)
        .setParameter("repositoryId", repositoryId)
        .setLockMode(LockModeType.PESSIMISTIC_WRITE)
        .getResultList();
  }

  // --- reading ---------------------------------------------------------------------------------

  /** Every rule, repository then rule id. */
  @Transactional
  public List<MetricRule> rules() {
    return list(null, null, null);
  }

  /** The rules matching every non-null filter, repository then rule id. */
  @Transactional
  public List<MetricRule> list(String projectId, String repositoryId, RuleState state) {
    StringBuilder where = new StringBuilder(" where 1 = 1");
    if (projectId != null) {
      where.append(" and r.projectId = :projectId");
    }
    if (repositoryId != null) {
      where.append(" and r.repositoryId = :repositoryId");
    }
    if (state != null) {
      where.append(" and r.state = :state");
    }
    TypedQuery<MetricRuleEntity> query =
        em().createQuery(
                "select r from MetricRuleEntity r" + where + " order by r.repositoryId, r.ruleId",
                MetricRuleEntity.class);
    if (projectId != null) {
      query.setParameter("projectId", projectId);
    }
    if (repositoryId != null) {
      query.setParameter("repositoryId", repositoryId);
    }
    if (state != null) {
      query.setParameter("state", state);
    }
    return query.getResultList().stream().map(MetricRuleEntity::toRule).toList();
  }

  /** The rule, if the repository declares it. */
  @Transactional
  public Optional<MetricRule> find(String repositoryId, String ruleId) {
    return Optional.ofNullable(
            em().find(MetricRuleEntity.class, new MetricRuleEntity.Key(repositoryId, ruleId)))
        .map(MetricRuleEntity::toRule);
  }

  /** The rule's latest {@code limit} state changes, newest first. */
  @Transactional
  public List<RuleTransition> transitions(String repositoryId, String ruleId, int limit) {
    return em().createQuery(
            "select t from MetricRuleTransitionEntity t where t.repositoryId = :repositoryId"
                + " and t.ruleId = :ruleId order by t.at desc",
            MetricRuleTransitionEntity.class)
        .setParameter("repositoryId", repositoryId)
        .setParameter("ruleId", ruleId)
        .setMaxResults(limit)
        .getResultList()
        .stream()
        .map(MetricRuleTransitionEntity::toTransition)
        .toList();
  }

  // --- evaluating ------------------------------------------------------------------------------

  /**
   * Writes one evaluation onto the rule and answers its transition, if the state changed. Empty,
   * and nothing written, when the rule is gone (a release removed it meanwhile) or its definition
   * changed since {@code evaluated} was read — the next run judges the new one.
   */
  @Transactional
  public Optional<RuleTransition> record(
      MetricRule evaluated, RuleEvaluation evaluation, Instant now) {
    EntityManager em = em();
    MetricRuleEntity row =
        em.find(
            MetricRuleEntity.class,
            new MetricRuleEntity.Key(evaluated.repositoryId(), evaluated.ruleId()),
            LockModeType.PESSIMISTIC_WRITE);
    if (row == null
        // Compared as definitions, not as text: jsonb rewrites the spacing and the key order.
        || !RuleDefinition.fromJson(row.definition).equals(evaluated.definition())
        || !Objects.equals(row.application, evaluated.application())
        || !Objects.equals(row.error, evaluated.error())) {
      return Optional.empty();
    }
    Instant at = stored(now);
    RuleState before = row.state;
    row.lastValue = evaluation.value();
    row.warmingUp = evaluation.warmingUp();
    row.coveredFrom = stored(evaluation.coveredFrom());
    row.note = evaluation.note();
    row.updatedAt = at;
    if (evaluation.state() == before) {
      return Optional.empty();
    }
    row.state = evaluation.state();
    row.stateSince = at;
    Instant when = writeTransition(em, row, before, evaluation.state(), evaluation.value(), at);
    return Optional.of(
        transition(
            row, before, evaluation.state(), evaluation.value(), when,
            RuleTransition.Cause.EVALUATED));
  }

  /** Stores (or with null clears) the work issue a rule holds; false when there is no such rule. */
  @Transactional
  public boolean setOpenIssue(String repositoryId, String ruleId, String qualifiedId) {
    MetricRuleEntity row =
        em().find(
                MetricRuleEntity.class,
                new MetricRuleEntity.Key(repositoryId, ruleId),
                LockModeType.PESSIMISTIC_WRITE);
    if (row == null) {
      return false;
    }
    row.openIssue = qualifiedId;
    return true;
  }

  /**
   * Writes a transition row at {@code at}, or one microsecond after the rule's latest when that is
   * not earlier (the key is the instant, and a fixed clock can hand out the same one twice).
   * Answers the instant it was written at.
   */
  private Instant writeTransition(
      EntityManager em, MetricRuleEntity rule, RuleState from, RuleState to, Double value,
      Instant at) {
    List<Instant> latest =
        em.createQuery(
                "select max(t.at) from MetricRuleTransitionEntity t where t.repositoryId ="
                    + " :repositoryId and t.ruleId = :ruleId",
                Instant.class)
            .setParameter("repositoryId", rule.repositoryId)
            .setParameter("ruleId", rule.ruleId)
            .getResultList();
    Instant when = at;
    if (!latest.isEmpty() && latest.getFirst() != null && !when.isAfter(latest.getFirst())) {
      when = latest.getFirst().plus(1, ChronoUnit.MICROS);
    }
    MetricRuleTransitionEntity row = new MetricRuleTransitionEntity();
    row.repositoryId = rule.repositoryId;
    row.ruleId = rule.ruleId;
    row.at = when;
    row.fromState = from;
    row.toState = to;
    row.value = value;
    em.persist(row);
    return when;
  }

  private static RuleTransition transition(
      MetricRuleEntity row,
      RuleState from,
      RuleState to,
      Double value,
      Instant at,
      RuleTransition.Cause cause) {
    return new RuleTransition(
        row.repositoryId,
        row.projectId,
        row.repoName,
        row.ruleId,
        from,
        to,
        value,
        at,
        cause,
        row.version,
        row.openIssue,
        descriptionOf(row));
  }

  /** The rule's description, from its stored definition; null when there is none to read. */
  private static String descriptionOf(MetricRuleEntity row) {
    if (row.definition == null) {
      return null;
    }
    try {
      return RuleDefinition.fromJson(row.definition).description();
    } catch (RuntimeException e) {
      return null;
    }
  }

  // --- points ----------------------------------------------------------------------------------

  /**
   * Inserts the points in one batch, skipping any already stored (same bucket, series and instant
   * — a seed and a flush may both carry one). Answers how many were new.
   */
  @Transactional
  public int insertPoints(List<RulePoint> points) {
    EntityManager em = em();
    int inserted = 0;
    for (RulePoint point : points) {
      inserted +=
          em.createNativeQuery(INSERT_POINT)
              .setParameter(1, point.sourceKey())
              .setParameter(2, point.seriesKey())
              .setParameter(3, stored(point.observedAt()))
              .setParameter(4, point.metric())
              .setParameter(5, point.attributesJson())
              .setParameter(6, point.type())
              .setParameter(7, point.temporality())
              .setParameter(8, point.value())
              .setParameter(9, point.histogram() == null ? null : point.histogram().toJson())
              .executeUpdate();
    }
    return inserted;
  }

  /** The bucket's points of {@code metric} observed at or after {@code since}, oldest first. */
  @Transactional
  public List<RulePoint> points(String sourceKey, String metric, Instant since) {
    return em().createQuery(
            "select p from MetricRulePointEntity p where p.sourceKey = :sourceKey"
                + " and p.metric = :metric and p.observedAt >= :since order by p.observedAt",
            MetricRulePointEntity.class)
        .setParameter("sourceKey", sourceKey)
        .setParameter("metric", metric)
        .setParameter("since", stored(since))
        .getResultList()
        .stream()
        .map(MetricRulePointEntity::toPoint)
        .toList();
  }

  /** The oldest stored point of the bucket's {@code metric}, if any. */
  @Transactional
  public Optional<Instant> oldestPoint(String sourceKey, String metric) {
    List<Instant> oldest =
        em().createQuery(
                "select min(p.observedAt) from MetricRulePointEntity p where p.sourceKey ="
                    + " :sourceKey and p.metric = :metric",
                Instant.class)
            .setParameter("sourceKey", sourceKey)
            .setParameter("metric", metric)
            .getResultList();
    return oldest.isEmpty() ? Optional.empty() : Optional.ofNullable(oldest.getFirst());
  }

  /** Deletes every point observed before {@code cutoff}; answers how many went. */
  @Transactional
  public int purgePointsBefore(Instant cutoff) {
    return em().createQuery("delete from MetricRulePointEntity p where p.observedAt < :cutoff")
        .setParameter("cutoff", stored(cutoff))
        .executeUpdate();
  }

  /**
   * Deletes the points of every (bucket, metric) pair no live rule reads any more — a removed
   * rule's series, or a rule whose metric changed. {@code read} maps a bucket to the metrics read
   * in it. Answers how many points went.
   */
  @Transactional
  public int purgeUnread(Map<String, Set<String>> read) {
    EntityManager em = em();
    List<Object[]> stored =
        em.createQuery(
                "select distinct p.sourceKey, p.metric from MetricRulePointEntity p",
                Object[].class)
            .getResultList();
    int purged = 0;
    for (Object[] pair : stored) {
      String sourceKey = (String) pair[0];
      String metric = (String) pair[1];
      if (read.getOrDefault(sourceKey, Set.of()).contains(metric)) {
        continue;
      }
      purged +=
          em.createQuery(
                  "delete from MetricRulePointEntity p where p.sourceKey = :sourceKey"
                      + " and p.metric = :metric")
              .setParameter("sourceKey", sourceKey)
              .setParameter("metric", metric)
              .executeUpdate();
    }
    return purged;
  }

  /** Deletes every transition older than {@code cutoff}; answers how many went. */
  @Transactional
  public int purgeTransitionsBefore(Instant cutoff) {
    return em().createQuery("delete from MetricRuleTransitionEntity t where t.at < :cutoff")
        .setParameter("cutoff", stored(cutoff))
        .executeUpdate();
  }

  /** Point counts per bucket, for a test or a log line. */
  @Transactional
  public Map<String, Long> pointCounts() {
    Map<String, Long> counts = new HashMap<>();
    em().createQuery(
            "select p.sourceKey, count(p) from MetricRulePointEntity p group by p.sourceKey",
            Object[].class)
        .getResultList()
        .forEach(row -> counts.put((String) row[0], ((Number) row[1]).longValue()));
    return counts;
  }
}
