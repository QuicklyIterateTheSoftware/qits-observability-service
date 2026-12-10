package eu.wohlben.qits.telemetry.testdb;

import io.quarkus.arc.InjectableInstance;
import io.quarkus.hibernate.orm.PersistenceUnit;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;

/**
 * The suite's direct line to the four metric-rule tables (ticket qits-3215), past the store:
 * empties them before a test or a provider state, and counts rows by SQL where "it is in postgres"
 * is the point. Test code only.
 */
@ApplicationScoped
public class MetricRuleTables {

  @Inject
  @PersistenceUnit("observability")
  InjectableInstance<EntityManager> entityManager;

  /** Deletes every rule source and, by cascade, every rule and transition; and every point. */
  @Transactional
  public void clear() {
    EntityManager em = entityManager.getActive();
    em.createNativeQuery("DELETE FROM metric_rule_source").executeUpdate();
    em.createNativeQuery("DELETE FROM metric_rule_point").executeUpdate();
  }

  /** How many rows {@code table} holds. */
  @Transactional
  public long count(String table) {
    return ((Number)
            entityManager
                .getActive()
                .createNativeQuery("SELECT count(*) FROM " + table)
                .getSingleResult())
        .longValue();
  }
}
