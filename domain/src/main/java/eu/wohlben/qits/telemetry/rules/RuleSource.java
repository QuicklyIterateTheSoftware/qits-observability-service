package eu.wohlben.qits.telemetry.rules;

import java.time.Instant;

/**
 * Which release a repository's rules were read at ({@code metric_rule_source}), whether or not it
 * declared any: the SoftwareRelease listener's dedupe and its "older version" check. {@code
 * application} is null when no {@code deployments.yml} exists at the tag ({@code deploys} false);
 * {@code applicationDeclared} says the file named it with {@code application:}, so a later docker
 * event's package name may not replace it.
 */
public record RuleSource(
    String repositoryId,
    String projectId,
    String repoName,
    String version,
    String commitSha,
    String application,
    boolean applicationDeclared,
    boolean deploys,
    Instant loadedAt) {

  /** The bucket prefix the buffer files a {@code service.name} under ({@code TelemetryStore}). */
  public static final String SERVICE_KEY_PREFIX = "_service/";

  /** {@code _service/<application>}: where a deployed application's telemetry lands. */
  public static String sourceKeyOf(String application) {
    return SERVICE_KEY_PREFIX + application;
  }
}
