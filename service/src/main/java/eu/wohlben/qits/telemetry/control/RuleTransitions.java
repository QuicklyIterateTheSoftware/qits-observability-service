package eu.wohlben.qits.telemetry.control;

import eu.wohlben.qits.telemetry.rules.RuleTransition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.List;
import org.jboss.logging.Logger;

/** Hands a run's transitions to every {@link RuleTransitionListener}; never throws. */
@ApplicationScoped
public class RuleTransitions {

  private static final Logger LOG = Logger.getLogger(RuleTransitions.class);

  @Inject Instance<RuleTransitionListener> listeners;

  public void announce(List<RuleTransition> transitions) {
    if (transitions.isEmpty()) {
      return;
    }
    for (RuleTransitionListener listener : listeners) {
      try {
        listener.onTransitions(List.copyOf(transitions));
      } catch (RuntimeException e) {
        // WARN, never ERROR: this service's own ERROR logs feed its own issues.
        LOG.warnf("a rule transition listener failed: %s", e.toString());
      }
    }
  }
}
