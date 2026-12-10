package eu.wohlben.qits.telemetry.bus;

import eu.wohlben.qits.eventstream.QitsDurableEventListener;
import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.eventstream.control.EventFrame;
import eu.wohlben.qits.telemetry.control.RuleDeclarationSource;
import eu.wohlben.qits.telemetry.control.RuleReleases;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * The metric rules' door from the bus (ticket qits-3215): qits-ci's {@code SoftwareRelease},
 * consumed durably, handed to {@link RuleReleases}. Modelled on qits-deployments' {@code
 * bus/PdSoftwareReleaseSubscriber}: the payload decoded through {@link CanonicalJson} into a local
 * record, a fixed consumer id.
 *
 * <p><b>Replays from the epoch</b> on its first start, so every repository's newest release is read
 * once; after that the watermark carries it. Every artifact's event is taken, not only docker
 * images': a repository's rules are read at its first event of a version and the rest dedupe
 * (see {@link RuleReleases}). A release from before the event carried {@code projectId} / {@code
 * repoName} cannot be read by name and is skipped.
 *
 * <p>A read the git host could not answer, and that may succeed later, is thrown, which leaves the
 * event owed to the next sweep; anything else is settled with a WARN.
 */
@ApplicationScoped
public class RuleReleaseSubscriber implements QitsDurableEventListener {

  private static final Logger LOG = Logger.getLogger(RuleReleaseSubscriber.class);

  static final String SIGNATURE = "SoftwareRelease";

  /** Part of the storage contract: never rename it (see {@link #consumerId()}). */
  static final String CONSUMER_ID = "obs-rules-software-release";

  /** The fields of qits-ci's {@code SoftwareRelease} the rules read; the rest are ignored. */
  public record SoftwareReleasePayload(
      String repoId,
      String projectId,
      String repoName,
      String version,
      String packageType,
      String packageName) {}

  @Inject RuleReleases releases;

  @Override
  public String consumerId() {
    return CONSUMER_ID;
  }

  @Override
  public Set<String> signatures() {
    return Set.of(SIGNATURE);
  }

  @Override
  public boolean replayFromEpoch() {
    return true;
  }

  @Override
  public void onFrame(EventFrame frame) {
    SoftwareReleasePayload payload = decode(frame);
    if (payload == null) {
      return;
    }
    try {
      RuleReleases.Result result =
          releases.handle(
              new RuleReleases.Release(
                  payload.repoId(),
                  payload.projectId(),
                  payload.repoName(),
                  payload.version(),
                  payload.packageType(),
                  payload.packageName()));
      LOG.debugf(
          "%s %s (%s@%s): %s",
          frame.name(), frame.id(), payload.repoName(), payload.version(), result.outcome());
    } catch (RuleDeclarationSource.ReadFailure e) {
      if (e.retryable()) {
        throw e;
      }
      LOG.warnf(
          "%s %s: the rules of %s@%s were not read: %s",
          frame.name(), frame.id(), payload.repoName(), payload.version(), e.getMessage());
    }
  }

  /** Null on anything that will not read as this payload, warned about, never thrown. */
  private static SoftwareReleasePayload decode(EventFrame frame) {
    try {
      return CanonicalJson.payloadTo(frame.payload(), SoftwareReleasePayload.class);
    } catch (RuntimeException e) {
      LOG.warnf("%s %s has an unreadable payload: %s", frame.name(), frame.id(), e.getMessage());
      return null;
    }
  }
}
