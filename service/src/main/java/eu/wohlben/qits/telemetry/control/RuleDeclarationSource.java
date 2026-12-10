package eu.wohlben.qits.telemetry.control;

import java.util.Optional;

/**
 * The port the metric rules read a repository's {@code .config/qits/} files through (ticket
 * qits-3215): one file at one released tag. The shipped implementation is {@code
 * githost/GitHostRuleDeclarationSource}, a read off qits-githost-goservice.
 *
 * <p><b>Absent is a supported configuration</b>, and it is what {@code %dev} and {@code %test}
 * run with ({@code qits.observability.githost.enabled=false}): the release listener then reads
 * nothing and loads no rules, every rule door answers what the store holds, and nothing else
 * changes. Injected as {@code Instance<RuleDeclarationSource>}.
 */
public interface RuleDeclarationSource {

  /**
   * The file at {@code path} in the repository at {@code refs/tags/<version>}, with the commit the
   * tag resolved to. Empty when the git host answers 404 (the file, or the tag, does not exist).
   *
   * @throws ReadFailure when the read could not be made or the git host refused it
   */
  Optional<Blob> read(String projectId, String repoName, String version, String path);

  /** A file's text and the commit it was read at ({@code Git-Commit-Sha}, null when not sent). */
  record Blob(String text, String commitSha) {}

  /**
   * A read that did not answer the question. {@code retryable} when asking again may succeed (a
   * transport failure, a 5xx, a 401/403/408/429): the release listener then leaves the event owed.
   */
  final class ReadFailure extends RuntimeException {
    private final boolean retryable;

    public ReadFailure(String message, boolean retryable) {
      super(message);
      this.retryable = retryable;
    }

    public ReadFailure(String message, Throwable cause, boolean retryable) {
      super(message, cause);
      this.retryable = retryable;
    }

    public boolean retryable() {
      return retryable;
    }
  }
}
