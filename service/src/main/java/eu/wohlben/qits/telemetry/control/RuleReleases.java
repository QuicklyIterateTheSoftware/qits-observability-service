package eu.wohlben.qits.telemetry.control;

import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.RuleSource;
import eu.wohlben.qits.telemetry.rules.RuleTransition;
import eu.wohlben.qits.telemetry.rules.persistence.MetricRuleStore;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * Loads a repository's rules from a release (ticket qits-3215): the work behind {@code
 * bus/RuleReleaseSubscriber}, free of the bus so a test hands it a release and a source directly.
 *
 * <h2>Which release counts</h2>
 *
 * <p>qits-ci publishes one {@code SoftwareRelease} per released artifact, so one version arrives
 * several times; the bus may also deliver an old one late. Per repository the store holds the
 * version last read ({@code metric_rule_source}): an older version is ignored, the same one is a
 * duplicate — except that a docker release of it may correct the application, when the repository
 * did not declare one (see {@link RuleApplications}). Only a newer version is read.
 *
 * <h2>What a read does</h2>
 *
 * <p>{@code deployments.yml} and {@code observability.yml} at {@code refs/tags/<version>}. No
 * deployments file: the repository deploys nothing, and its rules are listed NO_DATA with that
 * note. No observability file: no rules. Then the repository's rule set is <b>replaced as a
 * whole</b> ({@link MetricRuleStore#replace}), the recorder learns the new set, a new rule is seeded
 * from the buffer, and the appearances and removals go to the {@link RuleTransitionListener}s.
 *
 * <p>Every store call runs in a transaction of its own ({@code requiringNew}), the recorder's
 * {@code refreshInterests} and {@code seed} included: the durable listener calls in inside the
 * bus's claiming transaction on another datasource, and the two must not share one (a second
 * non-XA resource marks the claim rollback-only and it fails with ARJUNA016053). The transition
 * listeners touch no database here: {@code RuleStateAnnouncer} registers a synchronisation and
 * {@code RuleIssueReconciler} only notes and wakes its own thread. A read the git host could not answer is thrown when asking again may help, so the event stays
 * owed; the handling is idempotent by the version check, so a redelivery after a committed load is
 * a duplicate.
 */
@ApplicationScoped
public class RuleReleases {

  static final String DEPLOYMENTS_FILE = ".config/qits/deployments.yml";
  static final String RULES_FILE = ".config/qits/observability.yml";

  private static final Logger LOG = Logger.getLogger(RuleReleases.class);

  @Inject MetricRuleStore store;
  @Inject Instance<RuleDeclarationSource> sources;
  @Inject MetricRuleRecorder recorder;
  @Inject RuleTransitions transitions;
  @Inject TelemetryClock clock;

  /** One {@code SoftwareRelease}, as far as the rules need it. */
  public record Release(
      String repositoryId,
      String projectId,
      String repoName,
      String version,
      String packageType,
      String packageName) {

    boolean docker() {
      return "docker".equalsIgnoreCase(packageType);
    }
  }

  /** What became of a release. */
  public enum Outcome {
    /** The release names no repository, project, name or version (an old event). */
    INCOMPLETE,
    /** This process has no rules database, or no way to read the files. */
    UNAVAILABLE,
    /** A version older than the one held. */
    OLDER,
    /** The version held, already read. */
    DUPLICATE,
    /** The version held; its docker release corrected the application. */
    RENAMED,
    /** A new version, read and loaded. */
    LOADED
  }

  /** The outcome and the transitions the release caused (appearances, removals). */
  public record Result(Outcome outcome, List<RuleTransition> transitions) {}

  /** Handles a release with the configured source; UNAVAILABLE when there is none. */
  public Result handle(Release release) {
    if (!sources.isResolvable()) {
      return new Result(Outcome.UNAVAILABLE, List.of());
    }
    return handle(release, sources.get());
  }

  /**
   * Handles a release with {@code source}.
   *
   * @throws RuleDeclarationSource.ReadFailure when a file could not be read
   */
  public Result handle(Release release, RuleDeclarationSource source) {
    if (blank(release.repositoryId())
        || blank(release.projectId())
        || blank(release.repoName())
        || blank(release.version())) {
      return new Result(Outcome.INCOMPLETE, List.of());
    }
    if (!store.active()) {
      return new Result(Outcome.UNAVAILABLE, List.of());
    }
    Optional<RuleSource> held =
        QuarkusTransaction.requiringNew().call(() -> store.source(release.repositoryId()));
    if (held.isPresent()) {
      int order = Calver.compare(release.version(), held.get().version());
      if (order < 0) {
        return new Result(Outcome.OLDER, List.of());
      }
      if (order == 0) {
        return sameVersion(release, held.get());
      }
    }
    return load(release, source);
  }

  private Result sameVersion(Release release, RuleSource held) {
    String packaged = RuleApplications.ofPackage(release.packageName());
    if (!release.docker()
        || held.applicationDeclared()
        || !held.deploys()
        || packaged == null
        || packaged.equals(held.application())) {
      return new Result(Outcome.DUPLICATE, List.of());
    }
    Instant now = clock.now();
    QuarkusTransaction.requiringNew()
        .run(() -> store.renameApplication(release.repositoryId(), packaged, now));
    LOG.debugf(
        "the rules of %s read %s from %s on (its docker release names it)",
        release.repoName(), packaged, release.version());
    refresh(release.repositoryId());
    return new Result(Outcome.RENAMED, List.of());
  }

  private Result load(Release release, RuleDeclarationSource source) {
    Optional<RuleDeclarationSource.Blob> deployments =
        source.read(release.projectId(), release.repoName(), release.version(), DEPLOYMENTS_FILE);
    Optional<RuleDeclarationSource.Blob> rulesFile =
        source.read(release.projectId(), release.repoName(), release.version(), RULES_FILE);

    String declared = deployments.map(b -> RuleFileParser.application(b.text())).orElse(null);
    String application = null;
    if (deployments.isPresent()) {
      application =
          declared != null
              ? declared
              : release.docker() && RuleApplications.ofPackage(release.packageName()) != null
                  ? RuleApplications.ofPackage(release.packageName())
                  : RuleApplications.ofRepository(release.repoName());
    }
    String commitSha =
        rulesFile
            .map(RuleDeclarationSource.Blob::commitSha)
            .or(() -> deployments.map(RuleDeclarationSource.Blob::commitSha))
            .orElse(null);
    Instant now = clock.now();
    RuleSource ruleSource =
        new RuleSource(
            release.repositoryId(),
            release.projectId(),
            release.repoName(),
            release.version(),
            commitSha,
            application,
            declared != null,
            deployments.isPresent(),
            now);

    RuleFileParser.Parsed parsed =
        RuleFileParser.parse(rulesFile.map(RuleDeclarationSource.Blob::text).orElse(null));
    for (String problem : parsed.problems()) {
      LOG.warnf(
          "%s@%s: %s (the rest of the file still loads)",
          release.repoName(), release.version(), problem);
    }
    List<MetricRule> declaredRules = new ArrayList<>();
    for (RuleFileParser.Declared rule : parsed.rules()) {
      declaredRules.add(
          new MetricRule(
              release.repositoryId(),
              rule.definition().id(),
              release.projectId(),
              release.repoName(),
              application,
              release.version(),
              commitSha,
              rule.definition(),
              rule.error(),
              null,
              null,
              null,
              null,
              false,
              null,
              null,
              null));
    }
    List<RuleTransition> changed =
        QuarkusTransaction.requiringNew()
            .call(() -> store.replace(ruleSource, declaredRules, now));
    LOG.debugf(
        "%s@%s declares %d metric rules", release.repoName(), release.version(),
        declaredRules.size());
    refresh(release.repositoryId());
    transitions.announce(changed);
    return new Result(Outcome.LOADED, changed);
  }

  /** The recorder learns the new rule set, and the repository's rules are seeded from the buffer. */
  private void refresh(String repositoryId) {
    try {
      // refreshInterests reads the store, a TxType.REQUIRED method: bare, it would join the bus's
      // claim transaction and enlist this datasource beside the eventstream one (ARJUNA016053).
      QuarkusTransaction.requiringNew().run(recorder::refreshInterests);
      List<MetricRule> rules =
          QuarkusTransaction.requiringNew().call(() -> store.list(null, repositoryId, null));
      QuarkusTransaction.requiringNew().run(() -> recorder.seed(rules));
    } catch (RuntimeException e) {
      // The rules are loaded; a seed that failed only means they warm up from live data.
      LOG.warnf("the rules of repository %s could not be seeded: %s", repositoryId, e.toString());
    }
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }
}
