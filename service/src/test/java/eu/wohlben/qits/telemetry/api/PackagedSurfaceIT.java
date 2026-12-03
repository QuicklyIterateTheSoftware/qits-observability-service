package eu.wohlben.qits.telemetry.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.telemetry.testdb.EmbeddedPgResource;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;

/**
 * The surface of the <em>packaged artifact</em> — the fast-jar under {@code -DskipITs=false}, the
 * GraalVM binary under {@code -Dnative} — because that is the only place a whole class of failure
 * is visible. {@link OtelReceiverIT} covers the ingest half of the artifact; this covers the
 * serving half: the API, the readiness probe and the API document, all under the
 * {@code /observability} prefix the edge routes here.
 *
 * <p>ITs are skipped by default ({@code skipITs} in the root pom) because they need a `package`.
 * Ask for them explicitly.
 */
@QuarkusIntegrationTest
@QuarkusTestResource(value = EmbeddedPgResource.class, restrictToAnnotatedClass = true)
class PackagedSurfaceIT {

  @Test
  void realRoutesAnswerAndAMistypedOneIs404() {
    given()
        .when()
        .get("/observability/api/telemetry/store")
        .then()
        .statusCode(200)
        .contentType(ContentType.JSON);
    given().when().get("/observability/api/nope").then().statusCode(404);
  }

  @Test
  void aPlainGetOnTheStreamIsAnError() {
    // websockets-next claims only the upgrade, so a plain GET on /observability/stream must not
    // answer as a page.
    var response = given().when().get("/observability/stream").then().extract();
    assertTrue(
        response.statusCode() >= 400,
        "a plain GET on the stream path must be an error, not a page; got: "
            + response.statusCode());
  }

  @Test
  void theReadinessEndpointIsWhereTheDeploymentLooksForIt() {
    given()
        .when()
        .get("/observability/q/health/ready")
        .then()
        .statusCode(200)
        .body("status", org.hamcrest.Matchers.equalTo("UP"));
  }

  @Test
  void theApiDocumentAndItsUiAreServedUnderTheSegment() {
    // Both live under quarkus.http.non-application-root-path, which sits OUTSIDE quarkus.rest.path
    // and carries /observability on its own.
    given().when().get("/observability/q/openapi").then().statusCode(200);
    given().when().get("/observability/q/swagger-ui/").then().statusCode(200);
  }
}
