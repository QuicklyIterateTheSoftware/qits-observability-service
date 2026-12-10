package eu.wohlben.qits.telemetry.control;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** An in-memory {@link RuleDeclarationSource}: files per version, and every read recorded. */
public class FakeRuleSource implements RuleDeclarationSource {

  private final Map<String, Blob> files = new HashMap<>();
  public final List<String> reads = new ArrayList<>();
  public RuntimeException failure;

  public FakeRuleSource put(String version, String path, String text) {
    files.put(version + " " + path, new Blob(text, "sha-" + version));
    return this;
  }

  public FakeRuleSource deployments(String version, String text) {
    return put(version, RuleReleases.DEPLOYMENTS_FILE, text);
  }

  public FakeRuleSource rules(String version, String text) {
    return put(version, RuleReleases.RULES_FILE, text);
  }

  @Override
  public Optional<Blob> read(String projectId, String repoName, String version, String path) {
    reads.add(repoName + "@" + version + " " + path);
    if (failure != null) {
      throw failure;
    }
    return Optional.ofNullable(files.get(version + " " + path));
  }
}
