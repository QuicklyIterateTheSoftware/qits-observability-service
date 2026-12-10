package eu.wohlben.qits.telemetry.githost;

import eu.wohlben.qits.telemetry.control.RuleDeclarationSource;
import eu.wohlben.qits.telemetry.control.RuleDeclarationSource.Blob;
import eu.wohlben.qits.telemetry.control.RuleDeclarationSource.ReadFailure;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The blob read itself, free of CDI so {@code contracts/GitHostConsumerPactTest} runs it against
 * the pact mock: {@code GET {url}/git/<projectId>/<repoName>/blob/refs%2Ftags%2F<version>/<path>}
 * under the service's bearer. 200 is the file and its {@value #COMMIT_SHA_HEADER}; 404 is no file;
 * anything else is a {@link ReadFailure}, retryable as qits-deployments' {@code GitHostSpecSource}
 * decides it.
 */
public final class GitHostBlobs {

  /** The header the git host answers every blob read with: the commit the rev resolved to. */
  public static final String COMMIT_SHA_HEADER = "Git-Commit-Sha";

  private final String url;
  private final Supplier<Optional<String>> bearer;
  private final HttpClient client;
  private final Duration timeout;

  public GitHostBlobs(
      String url, Supplier<Optional<String>> bearer, HttpClient client, Duration timeout) {
    this.url = url.replaceAll("/+$", "");
    this.bearer = bearer;
    this.client = client;
    this.timeout = timeout;
  }

  /** See {@link RuleDeclarationSource#read}. */
  public Optional<Blob> read(String projectId, String repoName, String version, String path) {
    return readAt(projectId, repoName, "refs/tags/" + version, path);
  }

  /** The file at any rev: a tag ref, a branch, a sha. {@link #read} is the tag case. */
  public Optional<Blob> readAt(String projectId, String repoName, String rev, String path) {
    String target = blobUrl(url, projectId, repoName, rev, path);
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(target)).timeout(timeout).GET();
    String token =
        bearer
            .get()
            .filter(value -> !value.isBlank())
            .orElseThrow(
                () ->
                    new ReadFailure(
                        "could not read "
                            + target
                            + ": no machine bearer from the `qits` oidc client"
                            + " (quarkus.oidc-client.qits)",
                        true));
    request.header("Authorization", "Bearer " + token);
    HttpResponse<String> response;
    try {
      response =
          client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ReadFailure("interrupted while reading " + target, e, false);
    } catch (Exception e) {
      throw new ReadFailure("could not read " + target + ": " + e, e, true);
    }
    if (response.statusCode() == 404) {
      return Optional.empty();
    }
    if (response.statusCode() != 200) {
      int status = response.statusCode();
      throw new ReadFailure(
          "could not read " + target + ": the git host answered " + status,
          status >= 500 || status == 401 || status == 403 || status == 408 || status == 429);
    }
    String sha =
        response
            .headers()
            .firstValue(COMMIT_SHA_HEADER)
            .map(String::strip)
            .filter(value -> !value.isEmpty())
            .orElse(null);
    return Optional.of(new Blob(response.body() == null ? "" : response.body(), sha));
  }

  /** The name-addressed blob route, the rev's slashes encoded as one path segment. */
  static String blobUrl(String url, String projectId, String repoName, String rev, String path) {
    return url + "/git/" + projectId + "/" + repoName + "/blob/" + rev.replace("/", "%2F") + "/"
        + path;
  }
}
