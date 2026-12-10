package eu.wohlben.qits.telemetry.control;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An in-memory {@link RuleIssueDesk}: every call recorded, issues numbered {@code proj-1, proj-2…},
 * and a failure, a gone issue or an already-resolved one armed per test.
 */
public class FakeRuleIssueDesk implements RuleIssueDesk {

  /** What was filed. */
  public record Opened(String qualifiedId, String projectId, String title, String description) {}

  public final List<Opened> opened = new ArrayList<>();
  public final List<String> comments = new ArrayList<>();
  public final List<String> resolved = new ArrayList<>();

  /** The next call of any kind throws this, once. */
  public volatile RuntimeException failNext;

  /** Every resolve throws this while set. */
  public volatile RuntimeException failResolves;

  /** Issues qits-projects no longer knows (404 on comment and resolve). */
  public final Set<String> gone = ConcurrentHashMap.newKeySet();

  /** Issues a person resolved first (409 on resolve). */
  public final Set<String> alreadyResolved = ConcurrentHashMap.newKeySet();

  private int next = 1;

  public synchronized void reset() {
    opened.clear();
    comments.clear();
    resolved.clear();
    gone.clear();
    alreadyResolved.clear();
    failNext = null;
    failResolves = null;
  }

  private void maybeFail() {
    RuntimeException failure = failNext;
    if (failure != null) {
      failNext = null;
      throw failure;
    }
  }

  @Override
  public synchronized String open(String projectId, String title, String description) {
    maybeFail();
    String id = "proj-" + next++;
    opened.add(new Opened(id, projectId, title, description));
    return id;
  }

  @Override
  public synchronized boolean comment(String qualifiedId, String body) {
    maybeFail();
    if (gone.contains(qualifiedId)) {
      return false;
    }
    comments.add(qualifiedId + ": " + body);
    return true;
  }

  @Override
  public synchronized boolean resolve(String qualifiedId, String reason) {
    maybeFail();
    if (failResolves != null) {
      throw failResolves;
    }
    if (gone.contains(qualifiedId) || alreadyResolved.contains(qualifiedId)) {
      return false;
    }
    resolved.add(qualifiedId + ": " + reason);
    return true;
  }
}
