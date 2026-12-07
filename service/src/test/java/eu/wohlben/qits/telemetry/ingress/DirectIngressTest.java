package eu.wohlben.qits.telemetry.ingress;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.restassured.config.RedirectConfig;
import io.restassured.config.RestAssuredConfig;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.math.BigInteger;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-observability with {@code tls: wildcard} (qits-3260): it serves TLS on 443 from the
 * handed-over certificate, follows a renewal without a restart, and does what the edge did in
 * front of it. Every request needs a platform credential, on the TLS port and on the plain port
 * alike, except health, OTLP ingest (which exporters send without one) and the API document pages,
 * which a signed-in browser's session opens.
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class DirectIngressTest {

  private static final String HOST = DirectIngressProfile.HOST;

  private static final String API = "/observability/api/telemetry/store";

  MockIdp idp;

  TlsFiles files;

  @Inject Vertx vertx;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  @TestHTTPResource("/")
  URL plain;

  record Answer(int status, List<String> challenges, BigInteger serial) {}

  @BeforeEach
  void freshIdp() {
    idp.reset();
  }

  @Test
  @TestSecurity(user = "operator", roles = "qits:admin")
  void anAnonymousCallIsRefusedByTheGateOnBothPorts() throws Exception {
    for (boolean ssl : new boolean[] {true, false}) {
      Answer answer = send(ssl ? tls : plain, ssl, HttpMethod.GET, API, null, null, null);
      assertEquals(401, answer.status(), ssl ? "TLS" : "plain");
      String authority = HOST + ":" + (ssl ? tls : plain).getPort();
      assertEquals(
          List.of("Bearer realm=\"" + authority + "\"", "Basic realm=\"" + authority + "\""),
          answer.challenges(),
          ssl ? "TLS" : "plain");
    }
  }

  @Test
  void otlpIngestStaysOpenWithoutACredentialOnBothPorts() throws Exception {
    // The self-export to http://localhost:8080 and exporters on the wire alias send none.
    for (boolean ssl : new boolean[] {true, false}) {
      for (String signal : List.of("traces", "logs", "metrics")) {
        Answer answer =
            send(
                ssl ? tls : plain,
                ssl,
                HttpMethod.POST,
                "/observability/api/otel/v1/" + signal,
                null,
                null,
                "application/x-protobuf");
        assertEquals(200, answer.status(), (ssl ? "TLS " : "plain ") + signal);
      }
    }
  }

  @Test
  void healthStaysOpenForTheDeployersProbe() {
    given().get("/observability/q/health/live").then().statusCode(200);
    given().get("/observability/q/metrics").then().statusCode(401);
  }

  @Test
  @TestSecurity(user = "operator", roles = "qits:admin")
  void aPlatformBearerReachesTheApi() {
    given()
        .header("Authorization", "Bearer " + idp.token().audience("qits-platform").mint())
        .get(API)
        .then()
        .statusCode(200);
    given()
        .header("Authorization", "Bearer " + idp.token().audience("dev-qits-ci").mint())
        .get(API)
        .then()
        .statusCode(401);
  }

  @Test
  @TestSecurity(user = "operator", roles = "qits:admin")
  void aCommissionedTokenIsIntrospectedByTheGate() {
    String jwt = idp.token().audience("qits-platform").groups("qits:admin").mint();
    idp.service()
        .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", jwt, "expiresIn", 300));
    given()
        .header("Authorization", basic("token:qits_tok_from-qits-observe"))
        .get(API)
        .then()
        .statusCode(200);
  }

  @Test
  void aSignedInBrowserOpensTheApiDocument() {
    idp.service()
        .stub(
            "POST",
            "/idp/api/sessions/introspect",
            Map.of(
                "userId", "u-1",
                "username", "operator",
                "expiresAt", Instant.now().plusSeconds(3600).toString()));
    given()
        .header("Cookie", "qits-session=live-cookie")
        .get("/observability/q/openapi")
        .then()
        .statusCode(200);
    // The session opens the page only, never an API.
    given().header("Cookie", "qits-session=live-cookie").get(API).then().statusCode(401);
  }

  @Test
  void aNavigationWithoutASessionIsSentToTheLoginPage() {
    given()
        .config(RestAssuredConfig.config().redirect(RedirectConfig.redirectConfig().followRedirects(false)))
        .header("Host", HOST)
        .header("Sec-Fetch-Mode", "navigate")
        .header("Accept", "text/html")
        .get("/observability/q/swagger-ui/")
        .then()
        .statusCode(302)
        .header("Location", startsWith("https://idp.qits." + DirectIngressProfile.DOMAIN + "/idp/login?"));
  }

  @Test
  void theLandingPagesPreflightIsAnswered() {
    given()
        .header("Origin", "https://qits." + DirectIngressProfile.DOMAIN)
        .header("Access-Control-Request-Method", "GET")
        .header("Access-Control-Request-Headers", "authorization")
        .options(API)
        .then()
        .statusCode(204)
        .header(
            "Access-Control-Allow-Origin", equalTo("https://qits." + DirectIngressProfile.DOMAIN))
        .header("Access-Control-Allow-Headers", containsString("authorization"));
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    String health = "/observability/q/health/live";
    assertEquals(200, send(tls, true, HttpMethod.GET, health, null, null, null).status());
    assertEquals(
        421,
        send(tls, true, HttpMethod.GET, health, "registry.qits.example.test", null, null).status());
    assertEquals(
        200,
        send(plain, false, HttpMethod.GET, health, "registry.qits.example.test", null, null)
            .status());
  }

  @Test
  void aRenewedCertificateIsServedWithoutARestart() throws Exception {
    String health = "/observability/q/health/live";
    BigInteger before = send(tls, true, HttpMethod.GET, health, null, null, null).serial();
    BigInteger next = files.write(before.longValue() + 100);
    long deadline = System.currentTimeMillis() + 15_000;
    BigInteger served = before;
    while (System.currentTimeMillis() < deadline && !next.equals(served)) {
      Thread.sleep(250);
      served = send(tls, true, HttpMethod.GET, health, null, null, null).serial();
    }
    assertEquals(next, served);
  }

  private Answer send(
      URL base,
      boolean ssl,
      HttpMethod method,
      String path,
      String host,
      String authorization,
      String contentType)
      throws Exception {
    HttpClient client =
        vertx.createHttpClient(
            new HttpClientOptions()
                .setSsl(ssl)
                .setTrustAll(true)
                .setVerifyHost(false)
                .setKeepAlive(false));
    try {
      RequestOptions options =
          new RequestOptions()
              .setMethod(method)
              .setServer(SocketAddress.inetSocketAddress(base.getPort(), base.getHost()))
              .setHost(host == null ? HOST : host)
              .setPort(base.getPort())
              .setURI(path);
      if (authorization != null) {
        options.putHeader("Authorization", authorization);
      }
      if (contentType != null) {
        options.putHeader("Content-Type", contentType);
      }
      return client
          .request(options)
          .compose(
              request ->
                  request
                      .send(Buffer.buffer())
                      .map(
                          response -> {
                            BigInteger serial = null;
                            if (ssl) {
                              try {
                                serial =
                                    ((X509Certificate)
                                            request.connection().peerCertificates().get(0))
                                        .getSerialNumber();
                              } catch (Exception e) {
                                throw new IllegalStateException(e);
                              }
                            }
                            return new Answer(
                                response.statusCode(),
                                response.headers().getAll("WWW-Authenticate"),
                                serial);
                          }))
          .toCompletionStage()
          .toCompletableFuture()
          .get(10, TimeUnit.SECONDS);
    } finally {
      client.close();
    }
  }

  private static String basic(String pair) {
    return "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
  }
}
