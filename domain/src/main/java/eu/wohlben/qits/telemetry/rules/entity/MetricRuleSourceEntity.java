package eu.wohlben.qits.telemetry.rules.entity;

import eu.wohlben.qits.db.exposure.Technical;
import eu.wohlben.qits.telemetry.rules.RuleSource;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * A row of {@code metric_rule_source} (V2): the release a repository's rules were last read at.
 * The release listener's own bookkeeping — what a person reads is the rules, which carry the same
 * version and application.
 */
@Technical(
    reason =
        "release-listener bookkeeping: the version each repository's rules were read at, for the"
            + " dedupe and the older-version check; the rules carry what a reader needs")
@Entity
@Table(name = "metric_rule_source")
public class MetricRuleSourceEntity {

  @Id
  @Column(name = "repository_id", columnDefinition = "text")
  public String repositoryId;

  @Column(name = "project_id", nullable = false, columnDefinition = "text")
  public String projectId;

  @Column(name = "repo_name", nullable = false, columnDefinition = "text")
  public String repoName;

  @Column(name = "version", nullable = false, columnDefinition = "text")
  public String version;

  @Column(name = "commit_sha", columnDefinition = "text")
  public String commitSha;

  @Column(name = "application", columnDefinition = "text")
  public String application;

  @Column(name = "application_declared", nullable = false)
  public boolean applicationDeclared;

  @Column(name = "deploys", nullable = false)
  public boolean deploys;

  @Column(name = "loaded_at", nullable = false)
  public Instant loadedAt;

  public RuleSource toSource() {
    return new RuleSource(
        repositoryId,
        projectId,
        repoName,
        version,
        commitSha,
        application,
        applicationDeclared,
        deploys,
        loadedAt);
  }

  public void assign(RuleSource source) {
    repositoryId = source.repositoryId();
    projectId = source.projectId();
    repoName = source.repoName();
    version = source.version();
    commitSha = source.commitSha();
    application = source.application();
    applicationDeclared = source.applicationDeclared();
    deploys = source.deploys();
    loadedAt = source.loadedAt();
  }
}
