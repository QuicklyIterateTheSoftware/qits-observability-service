package eu.wohlben.qits.telemetry.ingress;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import java.util.List;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;

/**
 * Without {@code tls: wildcard} the service runs exactly as behind the edge: plain HTTP only, no
 * gate, no CORS of its own, and no TLS port. The declared anonymous and session paths act only
 * while the gate is on.
 */
@QuarkusTest
class EdgeModeTest {

  @Test
  void nothingOfDirectIngressIsOn() {
    var config = ConfigProvider.getConfig();
    assertFalse(config.getValue("qits.ingress.auth.enabled", Boolean.class));
    assertFalse(config.getValue("qits.ingress.cors.enabled", Boolean.class));
    assertFalse(config.getValue("qits.ingress.docker-realm", Boolean.class));
    assertTrue(config.getOptionalValue("quarkus.http.tls-configuration-name", String.class).isEmpty());
    assertTrue(config.getOptionalValue("qits.ingress.hosts", String.class).isEmpty());
    // Declared, but they act only while the gate is on.
    assertEquals(
        List.of("/observability/api/otel/v1/*"),
        config.getValues("qits.ingress.anonymous-paths", String.class));
    assertEquals(
        List.of("/observability/q/swagger-ui/*", "/observability/q/openapi"),
        config.getValues("qits.ingress.session-paths", String.class));
  }

  @Test
  void anAnonymousCallAnswersAsToday() {
    given().get("/observability/q/health/live").then().statusCode(200);
    given().get("/observability/q/openapi").then().statusCode(200);
    given()
        .contentType("application/x-protobuf")
        .body(new byte[0])
        .post("/observability/api/otel/v1/logs")
        .then()
        .statusCode(200);
  }
}
