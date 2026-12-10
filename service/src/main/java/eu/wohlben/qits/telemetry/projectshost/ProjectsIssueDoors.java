package eu.wohlben.qits.telemetry.projectshost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.telemetry.control.RuleIssueDesk;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * qits-projects' issue doors themselves (ticket qits-3215), free of CDI so {@code
 * contracts/ProjectsConsumerPactTest} runs them against the pact mock. Written like qits-deployments'
 * {@code projectshost/HttpHoldIssueDesk}:
 *
 * <pre>
 * POST &lt;url&gt;/work                         {archetype: ISSUE, project, title, description} → 201 {qualifiedId}
 * POST &lt;url&gt;/work/{qualifiedId}/comments  {body}                       → 200 (404: no such issue)
 * POST &lt;url&gt;/work/{qualifiedId}/status    {target: RESOLVED, reason}    → 200 (404, 409: nothing to resolve)
 * </pre>
 *
 * <p>{@code <url>} is {@code qits.observability.projects.url}, ending in {@code /projects/api}. An
 * ISSUE's create schema has no {@code repositoryId} (that is a TASK's), so none is sent: the
 * repository is in the title and the link. Read and written as JSON trees, so no wire type joins the
 * native image's reflection list.
 */
public final class ProjectsIssueDoors implements RuleIssueDesk {

  static final int DETAIL_MAX_CHARS = 300;

  private static final ObjectMapper JSON = new ObjectMapper();

  private final String url;
  private final Supplier<Optional<String>> bearer;
  private final HttpClient client;
  private final Duration timeout;

  public ProjectsIssueDoors(
      String url, Supplier<Optional<String>> bearer, HttpClient client, Duration timeout) {
    this.url = url == null ? "" : url.strip().replaceAll("/+$", "");
    this.bearer = bearer;
    this.client = client;
    this.timeout = timeout;
  }

  @Override
  public String open(String projectId, String title, String description) {
    return open(projectId, title, description, null);
  }

  /**
   * Files the issue, related to {@code relatedTo} (a work item of the same project) when it is not
   * null. The rules never relate one; the parameter is there for the pact's recording, the one ISSUE
   * create qits-projects records, which carries one.
   */
  public String open(String projectId, String title, String description, String relatedTo) {
    ObjectNode body = JSON.createObjectNode();
    body.put("archetype", "ISSUE");
    body.put("project", projectId);
    body.put("title", title);
    body.put("description", description);
    if (relatedTo != null) {
      body.put("relatedTo", relatedTo);
    }
    HttpResponse<String> response = send("/work", body);
    JsonNode created = answer("/work", response, 201);
    JsonNode qualifiedId = created.path("qualifiedId");
    if (!qualifiedId.isTextual() || qualifiedId.asText().isBlank()) {
      throw new Failure("qits-projects answered POST /work without `qualifiedId`");
    }
    return qualifiedId.asText();
  }

  @Override
  public boolean comment(String qualifiedId, String text) {
    String path = "/work/" + segment(qualifiedId) + "/comments";
    ObjectNode body = JSON.createObjectNode();
    body.put("body", text);
    HttpResponse<String> response = send(path, body);
    if (response.statusCode() == 404) {
      return false;
    }
    expect(path, response, 200);
    return true;
  }

  @Override
  public boolean resolve(String qualifiedId, String reason) {
    String path = "/work/" + segment(qualifiedId) + "/status";
    ObjectNode body = JSON.createObjectNode();
    body.put("target", "RESOLVED");
    body.put("reason", reason);
    HttpResponse<String> response = send(path, body);
    if (response.statusCode() == 404 || response.statusCode() == 409) {
      // Gone, or a person resolved it or made it obsolete first: nothing is left to resolve.
      return false;
    }
    expect(path, response, 200);
    return true;
  }

  private HttpResponse<String> send(String path, JsonNode body) {
    if (url.isBlank()) {
      throw new Failure("no address is configured for qits-projects");
    }
    String target = url + path;
    String token =
        bearer
            .get()
            .filter(value -> !value.isBlank())
            .orElseThrow(
                () ->
                    new Failure(
                        "no machine bearer from the `qits` oidc client (quarkus.oidc-client.qits)"
                            + " to POST "
                            + target
                            + " with"));
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(target))
            .timeout(timeout)
            .header("Authorization", "Bearer " + token)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();
    try {
      return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Failure("interrupted while calling POST " + target, e);
    } catch (Exception e) {
      throw new Failure("could not POST " + target + ": " + e, e);
    }
  }

  /** The status the door promises; the body is not read. */
  private static void expect(String path, HttpResponse<String> response, int expected) {
    if (response.statusCode() != expected) {
      throw new Failure(
          "qits-projects answered "
              + response.statusCode()
              + " to POST "
              + path
              + detailOf(response.body()));
    }
  }

  private static JsonNode answer(String path, HttpResponse<String> response, int expected) {
    if (response.statusCode() != expected) {
      throw new Failure(
          "qits-projects answered "
              + response.statusCode()
              + " to POST "
              + path
              + detailOf(response.body()));
    }
    try {
      JsonNode node = JSON.readTree(response.body() == null ? "" : response.body());
      if (node == null || !node.isObject()) {
        throw new Failure("POST " + path + " answered with no JSON object");
      }
      return node;
    } catch (Failure e) {
      throw e;
    } catch (Exception e) {
      throw new Failure("POST " + path + " answered with no JSON: " + e.getMessage(), e);
    }
  }

  private static String segment(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static String detailOf(String body) {
    if (body == null || body.isBlank()) {
      return "";
    }
    String stripped = body.strip().replaceAll("\\s+", " ");
    return ": "
        + (stripped.length() > DETAIL_MAX_CHARS
            ? stripped.substring(0, DETAIL_MAX_CHARS) + "…"
            : stripped);
  }
}
