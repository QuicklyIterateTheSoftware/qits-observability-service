# qits-observability — working notes

Read `README.md` first: it defines the boundary (receiver vs. producers), lists the routes and the
ports. This file is the working conventions on top of it.

## The two rules that shape everything

**A clone of this repo alone builds and tests green** — no monorepo, no docker, no network, no prior
`mvn install` elsewhere, no credentials. `mvn verify` is the gate. Anything that would break that is
not a tradeoff to weigh, it is the thing this repo exists to avoid.

That is why: the poms duplicate versions instead of inheriting them, and
`OtelStubTestResource` runs a `com.sun.net.httpserver.HttpServer` on an ephemeral port instead of
reaching a real OTLP collector. **Never make the suite depend on a live collector, on port 4317/4318,
or on the network.** `OtelTeeUnreachableTest` deliberately points at `http://localhost:1`, and that
must stay a fast connect-refused, not a timeout.

**`service/` compiles to a GraalVM native image**, the same rule qits-gateway and
qits-workspace-daemon carry, and it extends the clone-alone rule rather than qualifying it:
`.sdkmanrc` names `25.0.2-graalce`, so `sdk env` gives you a `native-image` and `./mvnw package
-Dnative` produces `service/target/qits-observability` in about 80 seconds with no container
involved.

Two consequences worth stating before you reach for a dependency or a static field:

- **A missing GraalVM does not fail the build.** Quarkus logs `Cannot find the native-image ...
  Attempting to fall back to container build` and shells docker with a 1.8 GB Mandrel image. Green
  either way, so the fallback is easy to be in without noticing — recognise it by the image pull.
- **Reflection, dynamic proxies, `ServiceLoader`, resources loaded by computed name and JNI/JNA all
  have to be registered**, and the failure lands at *runtime* in the binary while the JVM suite
  stays green. So does live machinery in a `static final`: Quarkus initialises application classes
  at build time, and anything holding threads or sockets then ends up in the image heap and is
  rejected outright — which is why `OtelForwarder`'s `HttpClient` is a bean field built in
  `@PostConstruct` rather than a class constant. If a native build needs configuration or a
  restructure to pass, that is part of the change, not a workaround.

## Package and module conventions

`eu.wohlben.qits.telemetry.*`, two maven modules. `service/` (artifactId `qits-telemetry`) holds
sub-packages `api` / `control` / `dto` / `error`; the directory and the artifactId disagree on purpose
(see the poms' header comments — directories are the git-history anchor, artifactIds are the settled
name).

`domain/` (artifactId `qits-telemetry-domain`) arrived with this context's first tables, the error
issues of epic qits-2538, and is the usual split: framework-free records and the rules they change by
in `…telemetry.issues` (`ErrorIssue`, `ErrorIssueDelta`, `ErrorIssues`), the JPA entities in
`…issues.entity`, `ErrorIssueStore` in `…issues.persistence`, and the Flyway lineage in
`db/observability/migration`. No web stack, no scheduler and no OTLP there: the aggregator that feeds
the store and the doors that read it are `service`'s. The datasource, persistence-unit and Flyway
keys stay in service's `application.properties` with every other app-level key, so the suite
inherits what ships. A new table goes in `domain/` as the next `V<n>__*.sql`, never by editing V1.

New ids are UUIDv7: mint them with `eu.wohlben.qits.id.Ids.newId()`; a SQL backfill that mints ids
uses `uuidv7()`. `UUID.randomUUID()` only for secrets, nonces or kept prefixes, under `@RandomUuid`
(qits-2910).

`api/` holds JAX-RS. `control/` holds the store, the decoder and the query service, and stays free
of JAX-RS annotations so it can be unit-tested without booting Quarkus — `TelemetryStoreTest` and
`TelemetryDecoderTest` are plain JUnit and should stay that way.

## Adding a dependency on another context

Don't. Declare a port in the package that needs it, inject it as `Instance<T>`, and make absent a
supported configuration with a documented behaviour, stated in its javadoc. No such port exists
today. The cross-project scoping ports (`RepositoryScopeGuard`, `WorkspaceLookup`) guarded only
the MCP tools, and were deleted with them in qits-1174 (`16ccb0a`).

**Read scoping comes back before any workspace sender does.** Reads are gated by role only (see
*Authentication*), which is safe only while every bucket holds a platform service's telemetry. Nothing
sends workspace telemetry today: the workspace daemon's `otel` launch toggle was removed in
`2d10d13`. Whoever brings a sender back must first restore read scoping, as a port that **fails
closed** by project rather than skipping the check, before any workspace bucket carries data. A port
that only enriches a response may degrade gracefully instead; say which in its javadoc.

Never add a JPA relation to another context's entity, and never add an entity without first
re-reading "Error issues" in the README: the buffer stays in memory, and an entity must be exposed
by a door (`EntityExposureTest`, `docs/entities.json`) or carry `@Technical` with a reason.
Telemetry references repositories and workspaces by the string ids an exporter stamped into its
resource attributes; those ids are not validated at ingest and are not foreign keys.

## Error issues

README "Error issues" is the behaviour. The rules that keep it true:

- **Ingest never waits on the database.** The hook is `aggregator.offer(decoded)` in
  `OtelReceiverResource.logs()`, after `store.addLogs` and `liveFeed.publishLogs`. `offer` takes one
  short in-memory lock, touches no database and never throws; the flush writes on its own schedule.
  Keep any new work on the write path inside the flush, never in `offer`.
- **WARN, never ERROR, anywhere on that path.** This service's own ERROR logs feed its own issues, so
  an ERROR about a failed flush would feed itself. The aggregator's WARN is throttled to once a
  minute; keep new log lines on the path DEBUG or a throttled WARN.
- **The flush transaction is the events seam.** `ErrorIssueFlushTransaction.write` runs
  `ErrorIssueStore.apply` and then `ErrorIssueAnnouncer.announce(FlushOutcome)` in one transaction.
  `FlushOutcome.opened()` are the inserted issues, `regressed()` the DISMISSED ones reopened (with the
  regressing occurrence's time and version). `ErrorIssueAnnouncer` turns them into
  `ErrorIssueOpened` / `ErrorIssueRegressed` (README "Events") and registers them with the
  transaction, publishing through `QitsEventBus` only on commit — never call `bus.publish` straight
  from inside the flush: its inline PUT and its `requiringNew` outbox row would outlive a rollback.
  A new event record goes in `events/EventWireReflection` and its test in the same commit.
- **The outbox datasource is always active.** qits-eventstream injects its `eventstream` unit
  directly, so `%dev` cannot switch it off like the issue store; it starts offline and unmigrated
  there instead. Every launched-process profile (`StoryProfile`, `EmbeddedPgResource`) hands out a
  `QITS_RESOURCE_EVENTSTREAM_*` triple and keeps the bus dark; `EmbeddedPgConfigSource` gives the
  suite a second database. `ErrorIssueAnnouncerTest` turns the bus on against a closed port and
  reads the outbox rows.
- **The rules are plain functions** (`issues/ErrorIssues`: `open`, `merge`, `dismiss`), so
  `ErrorIssueAggregatorTest` proves the fold, the cap, the hours and the regression over an
  in-memory sink with no Quarkus. Instants are cut to the microsecond before they are stored or
  answered, because that is what `timestamptz` keeps.
- **The persistence unit may be inactive** (`%dev`). `ErrorIssueStore` holds its `EntityManager` as an
  `InjectableInstance` and answers `active()`; inject the store, never the manager, in anything that
  must boot in `%dev`. `ErrorIssuesWithoutDatabaseTest` is that profile.
- **Tests**: `testdb/EmbeddedPg` is one zonky postgres per test JVM, handed to every `@QuarkusTest` by
  `EmbeddedPgConfigSource` and to the launched artifact by `StoryProfile` / `EmbeddedPgResource`.
  `%test` switches the flush and purge schedules off: call `aggregator.flush()` / `purge.purge()`.
  `testdb/ErrorIssueTables` empties the tables and reads rows back by SQL. The provider state
  `stored error issues` seeds three issues through the store; the first one's id,
  `0123456789abcdef0123456789abcdef`, is named by qits-projects' own state, so do not change it.

## Metric rules

README "Metric rules" is the behaviour (qits-3215). The rules that keep it true:

- **Ingest never waits for them either.** `ruleRecorder.offer(decoded)` in
  `OtelReceiverResource.metrics()` filters against an in-memory interest map and queues; the flush,
  the evaluation and the purge are scheduled (`%test`: off, call them).
- **The release listener's frame runs in the eventstream datasource's claim transaction**, so
  every store write in `RuleReleases` is `QuarkusTransaction.requiringNew()`; a replayed frame is
  harmless because the held version (`metric_rule_source`) answers DUPLICATE.
- **The evaluation is pure** (`rules/RuleEvaluator` in `domain/`, `RuleEvaluatorTest` plain JUnit).
- **The git host is a port** (`control/RuleDeclarationSource`), absent in `%dev`/`%test`; tests hand
  `RuleReleases.handle(release, source)` a `FakeRuleSource`. Provider state
  `metric rules of a deployed repository` seeds through that path.
- **Transitions are the issue seam**: `RuleTransitionListener.onTransitions` gets every
  `RuleTransition` after the store committed. `RuleStateAnnouncer` publishes `RuleStateChanged`
  (deferred to the end of the bus's claim transaction on the release path); `RuleIssueReconciler`
  only notes and wakes its own thread — **never call qits-projects from a listener**, it runs on the
  evaluating or the releasing thread.
- **The issue policy is a reconcile over the rows** (`control/RuleIssues`, plain Java,
  `RuleIssuesTest` with `FakeRuleIssueDesk`): only the pass writes `open_issue`, which is what keeps
  one issue per rule and retries a failed call. qits-projects is a port (`control/RuleIssueDesk`),
  absent in `%dev`/`%test`; the suite's `SuiteRuleIssueDesk` (`@Singleton`, so a test can read its
  fields) stands in, and `RuleIssuesFlowTest` drives `reconcile()`. An issue description is at most
  280 characters (qits-projects' limit), and an ISSUE takes no `repositoryId`.

## The buffer

`TelemetryStore`'s lock order is always `evictionLock → bucket monitor`, and appenders never take
`evictionLock` while holding a bucket monitor. Keep it that way; the two bounding tiers can
otherwise deadlock. Every mutation path must also stay byte-accounted — `account()` is called with a
negative delta on every eviction, and a missed one leaks the global ceiling. Eviction is likewise
counted: `evictOldestSpan` / `evictOldestLog` / `evictOldestMetricPoint` are the only places records
leave, so route new eviction paths through them rather than calling `removeFirst()` and leaving the
counter behind. `evictOldestMetricPoint` never takes a series' last point: callers only hand it a ring
of two or more, and the byte tiers find one through `longestSeries`, which answers null once every
series is down to its last point — that null is what stops them spinning.

**Bucket keys are opaque, and that is load-bearing.** `keyFor()` picks the workspace pair, then
`service.name`, then `_unscoped`; the REST surface hands the key out through `…/telemetry/sources`
and takes it back as `?source=`. No caller constructs one, so the tiers can change without a wire
change. The pair-shaped methods (`spans(repoId, workspaceId)` and friends) delegate to the
`…In(sourceKey)` twins.

Nothing here may need CDI: `TelemetryStoreTest` news the store up directly and stays plain JUnit.
That is why the eviction counters are `AtomicLong` fields and not metrics, and why `startedAt` is a
plain field that a `StartupEvent` observer merely re-stamps.

## Authentication

Two ways in. Both end in one `SecurityIdentity`, and Jakarta `@RolesAllowed({"qits:admin",
"qits:admin-agent", "qits:desk-admin", "qits:agent"})` decides for both, on the REST API and on the
stream's upgrade. `qits:admin-agent` is an admin workspace's agent (qits-628 follow-up),
`qits:desk-admin` the delivery desk's own role (epic qits-1621), and `qits:agent` a commissioned
agent's role. Only the error-issue dismiss excludes `qits:agent`. **That role check is the whole
read gate:** nothing narrows a read by project or workspace, and `…/telemetry/sources` lists every
bucket.

- **Forward-auth headers** — `X-Qits-User` / `X-Qits-Roles`, read by qits-auth-core's
  `ForwardAuthMechanism`. The service's own ingress gate drops them unless the caller presents a
  `qits:system` JWT, so no browser sends them. This way in goes with qits-1338 (epic qits-543), and
  the test suite already runs without it.
- **A person's bearer token** — `qits observe` calls this service's own host with the person's
  token from qits-platform-idp. The gate drops every `X-Qits-*` header from such a request, so
  headers cannot carry that person. `quarkus-oidc` checks the token
  (signature, issuer, and an `aud` that holds `qits-platform`, the one audience qits-platform-idp
  stamps on every token it mints), and its `groups` claim becomes the roles. Discovery is on: the
  tenant reads the idp's `/.well-known/openid-configuration` and takes the key address and the
  issuer from it, so a token whose `iss` is not the published issuer (`https://idp.qits.<domain>`)
  is refused. The issuer is never configuration: there is no `quarkus.oidc.token.issuer`.

A request with no `Authorization` header never reaches the token check, so header traffic is what it
was. A request with a token is decided by the token: OIDC's mechanism runs first, so a token that
does not validate is 401 even beside valid headers. The tenant is **on by default** and needs no
deploy config; `%dev` and `%test` turn it off. **Only a bearer ever fetches keys**
(`quarkus.oidc.jwks.resolve-early=false`): boot, header traffic and ingest make no JWKS fetch.
`BearerAuthTest` signs real RS256 tokens with a test key (`BearerAuthProfile` gives the extension
the public half); `BearerJwksTest` pins the shipped discovery and key fetch against `JwksStub`.
`IdpConsumerPactTest` is this service's pact with qits-idp-service (discovery and JWKS).

**`identity.isAnonymous()` is not a security state** — it means "no name for the audit row". A check
of the form `if (identity.isAnonymous()) deny` would look like a security control and be worth
nothing, because reaching this service at all already implies you are inside the trusted network.

**`X-Qits-*` is the gateway's reserved namespace, stripped from every inbound request
unconditionally**, so a client cannot forge one.

**The suite does not use forward-auth (epic qits-543, qits-1367).** A test names its identity with
`@TestSecurity` and the roles it means, or carries a real bearer from `BearerTokens` where token
validation is the point. The test config blanks the `%test` dev user and renames the forward headers
(`%test.qits.auth.forward.*` in `src/test/resources/application.properties`, which go with
qits-1338), so a header-less request is anonymous and a stray `X-Qits-User` authenticates nothing.
`BearerAuthTest.forwardedIdentityHeadersAreIgnored` is the one test that sends the headers, to prove
exactly that.

**Dev mode needs a bearer.** The `%dev` dev user goes with qits-1338, and `%dev` keeps the OIDC tenant
off, so a guarded route in `quarkus:dev` answers 401 until the tenant is pointed at an idp. Read it
with a person's token, for example `curl -H "Authorization: Bearer $(qits-token qits-platform)" ...`,
or through the `qits` CLI (`qits observe ...`) against a deployed instance.

None of this reaches ingest. `/observability/api/otel/v1/*` is allow-listed unauthenticated because
its callers are exporter SDKs in the platform services, not sessions — they carry no identity and
never traverse the front door at all, since every service sits unpublished on `qits-net`
(`migration-plan.md` §9 item 21). The gateway is a perimeter against the internet, not a boundary on
`qits-net`; do not write anything here as if it were. Nothing here keeps one project's telemetry out
of another's. See "Adding a dependency on another context" before any workspace telemetry arrives.

## The live stream

`/observability/stream` (`api/TelemetryStreamSocket`) pushes ingested records to `qits observe`,
filtered on the server. README "The live stream" is the wire protocol, shared with the CLI:
change it there first, and on both sides.

- **The hook is in `OtelReceiverResource`**, after each `store.add*`, and nowhere else. Not in
  `TelemetryStore` (it stays CDI-free).
- **Ingest never waits and never fails for it.** `control/TelemetryLiveFeed` returns at once with no
  subscriber, hands the batch to one dispatcher thread with a bounded backlog, and catches
  everything. Keep sends as `sendText(…).subscribe()`; never `sendTextAndAwait`.
- **Back-pressure is per connection** (`control/LiveConnection`): one frame on the wire, at most
  `qits.telemetry.stream.queue-size` waiting, the rest dropped and reported as `{"dropped": N}` each
  time the queue runs empty. A full dispatcher backlog is reported the same way.
- **DEBUG logging only.** This service exports its own logs to itself; an INFO line per frame would
  feed the stream it describes.
- `control/TelemetryFilter` is the matcher and stays plain Java (`TelemetryFilterTest` has no
  Quarkus). `TelemetryStreamFrame` is registered for reflection with the three DTOs it wraps; add any
  new type Jackson writes on this path there too.
- Tests: `TelemetryStreamSocketTest` (a real socket, real OTLP posts),
  `TelemetryStreamOverflowTest` (queue shrunk to 2), `security/BearerAuthTest` (the upgrade's door).
  The protocol has no acknowledgement, so a test waits for `TelemetryLiveFeed.subscribeFrames()` to
  move before it ingests.

## Tests

- Reset the store with `store.clear()` in `@BeforeEach`.
- `TelemetryFixtures` builds real `Export*ServiceRequest` protobufs. Seed the store through the real
  `TelemetryDecoder` rather than hand-constructing `StoredSpan`s where the decoding is part of what
  you're asserting.
- **The canary is the producer's-eye view.** `TelemetryFixtures.canaryLogsRequest` /
  `canaryTraceRequest` build one batch shaped like a platform service's OTel logging bridge —
  `service.name=qits-canary` plus an instance attribute, an INFO and an ERROR carrying
  `exception.type/message/stacktrace`, both inside one span. `CanaryLogStreamTest` posts it as bytes
  and answers every consumer question through the REST surface only; `OtelReceiverIT` runs the same
  batch through the packaged artifact once. Change the fixture and both move together, which is the
  point: the log-streaming plan's LB workstream is "one realistic payload, asserted where a reader
  reads it", not more decoder cases.
- App-level config lives in `src/main/resources/application.properties` —
  `quarkus.rest.path=/observability/api`, `quarkus.http.non-application-root-path=/observability/q`,
  the body limit, the OpenAPI info — and **the tests inherit it**. Quarkus merges
  main's copy into the test config rather than letting `src/test/resources/application.properties`
  shadow it, so the suite exercises the values that actually ship. Never re-declare an app-level key
  in test resources: the copy drifts, and the suite goes on asserting `/observability/*` while the
  packaged process serves something else. `src/test/resources/application.properties` is for values
  a test run genuinely needs to be *different*; today that is Flyway's `clean-at-start` for the test
  database, beside the test-harness lines.
- `OpenApiSchemaExportTest` writes `docs/openapi.yml` as a side effect. Regenerate and commit it
  whenever the REST surface changes:

      ./mvnw -pl service -am test -Dtest=OpenApiSchemaExportTest -Dsurefire.failIfNoSpecifiedTests=false

  It runs as a `@QuarkusTest`, so **the test classpath is indexed too**: any `@Path` resource under
  `src/test` lands in the committed document unless it is `@Operation(hidden = true)`. That is why
  `IdentityEchoResource` carries the annotation. The document should hold exactly the ten
  telemetry query operations, the three error-issue ones and the two metric-rule ones (qits-3215) —
  ingest is hidden on purpose.

  Response records nested in the controller generate as `Response`, `Response1`, `Response2`… and a
  generated client inherits those names, so each carries `@Schema(name = …)`. Give any new one a
  name too; the alternative is a renumbering that silently reshuffles every existing schema.
- `OtelReceiverIT` is one of nine `@QuarkusIntegrationTest`s — itself, `PackagedSurfaceIT`, and the
  seven story classes of the userflow catalogue below — and it runs against the *packaged* process
  — the fast-jar or, under `-Dnative`, the binary. It exists for native-image: protobuf decoding is
  the thing here that can be green in `OtelReceiverResourceTest` and broken in the image, and a boot
  check would not see it because nothing loads a message class until a body arrives. So it posts
  real OTLP bodies and reads them back through the REST query surface — a receiver that accepted the
  bytes and decoded nothing answers 200 all day. `skipITs` defaults true in the root pom and the
  `native` profile flips it, so a plain `mvn verify` stays as fast and as docker-free as it was;
  nothing here needs docker on either path. Keep it that way.
- **A `Failed to start quarkus` / `Port already bound: 8081` failure is the known flake**
  (`migration-plan.md` §9 item 14), not your change: `@QuarkusTest` restarts race for the test port.
  Re-run before investigating.

## The story catalogue

`service/src/test/java/.../telemetry/stories/**` plus `telemetry/TelemetryBootstrapIT` are this
repository's **userflows**: seven `@UserStory` methods, one per class, run as
`@QuarkusIntegrationTest`s against the **packaged** artifact beside a stand-in for the parent
qits-observability. A `verify` that names them writes `service/target/userstories/` — the proof as
documentation, each story with its own **observed** network diagram.

They are **browserless** (an `Interactions` parameter and no `Flow`), so the framework's transitive
Playwright never launches anything and no browser is downloaded.

| class                                | category     | subject                                             |
| ------------------------------------ | ------------ | --------------------------------------------------- |
| `TelemetryBootstrapIT`               | `ingest`     | the round trip, and the boot behind it               |
| `stories/ingest/UnreadableExportIT`  | `ingest`     | a batch this receiver cannot read, relayed anyway    |
| `stories/buffer/BufferEvictionIT`    | `buffer`     | the window, and the counter that says it moved       |
| `stories/faults/ParentTierIT`        | `faults`     | a parent that is slow, refusing or silent            |
| `stories/operations/OperatorInvestigationIT` | `operations` | source list → trace → stack trace → release   |
| `stories/reading/QuietReadsIT`       | `reading`    | an empty source, and no read leaving this process    |
| `stories/refusals/OneDoorEachIT`     | `refusals`   | one port, two doors                                  |

### What only a launched process can say

- **The two doors are different.** `OtelReceiverResource` is `@PermitAll` and
  `WorkspaceTelemetryController` is `@RolesAllowed` for the four reader roles, and a
  `@QuarkusTest` sees whatever its `@TestSecurity` identity is granted. A `NORMAL` launch has no
  test identity — a reader carries a bearer (`StoryTarget.operator()`) or nothing — so 401 / 403 /
  200 on one port is stated against the shipped security configuration.
- **The tee is real, and it is not in the exporter's way.** `OtelForwarder` builds its `HttpClient`
  in `@PostConstruct` precisely so the native image will have it, and the forward is `sendAsync`.
  "Ingest did not wait for the parent" is only a *measurement* against a far side that is
  deliberately slow in another process; on one heap a blocking forward would still look fast.
- **The cap is the shipped one.** `StoryProfile` overrides no `qits.telemetry.max-*` key, so the
  eviction story measures the 2,000-span figure a deployment really runs with.

### `stories/support/` — four classes, and why each exists

- **`StoryTarget`** — the paths, the four actors, the two request specs (`otlp()` sends the content
  type *bare*, because `OtelForwarder` relays what it received and a RestAssured charset would make
  the tee assertion be about the test), and the label helpers, which scrub through the very function
  the tap uses so an assertion and an observation cannot disagree.
- **`StoryProfile`** — one launched process for the whole catalogue. The two database triples (the
  issues and the events outbox, with the bus dark) and two runtime keys and nothing else, because a
  qits-observability deployment is a process, its databases and two addresses.
- **`StoryParent`** — the parent collector, purpose-built. It **replaced `qits-service-mock`'s
  `MockService`**, and the dependency went with it: a canned-JSON mock keyed on an exact
  `METHOD path` pair cannot answer OTLP protobuf, and cannot be armed from a story method's
  classloader (an attached handle refuses to stub), so it cannot express the stories this catalogue
  is mostly made of. This one answers real `Export*ServiceResponse` bytes, records
  `METHOD⇥TARGET⇥STATUS⇥TYPE⇥ENCODING` **before** answering, and arms `refuse` / `hangUp` /
  `answerSlowly` through files.
- **`StoryNetwork`** — both feeds in one call, so no class can wire half of them.

`StoryParent` does **not** replace `OtelStubTestResource`. That one is a real `HttpServer` capturing
request *bodies*, which is how `OtelTeeTest` proves byte-verbatim relay on the JVM; `StoryParent`
records method, target, status and the two relayed headers, which is what a userflow's observed
network edge is made of. **No story here claims the parent got the same bytes** — the recording holds
none.

### The rules these stories keep

- **The diagram is OBSERVED, never narrated.** `Interactions` records notes and nothing else — there
  is no `happened()` any more. Edges come from two taps: the framework's shipped
  `NetworkTaps.restAssured` for what a story sends *into* this process (the hand-copied
  `api/StoryNetworkFilter` was **deleted** when this catalogue was written — do not reintroduce
  one), and `StoryParent`'s access log for what the tee sent *out*.
- **Name the actor before you call.** A tap cannot know whether a caller is an exporter SDK, a
  granted operator or a reader the edge never named — on the wire three of those differ by two
  headers. `NetworkCapture.actor(...)` is reset at every story start.
- **Never put a distinction in a label.** Edges dedupe on the whole `(kind, from, to, label)`
  quadruple, so "the same route asked twice" is one arrow — which route a read addressed travels as
  a query, and the shipped tap drops the query inbound. Distinctions belong in `Interactions.note()`.
- **An absence is an assertion, never an edge.** "Nothing was retried", "the refusals cost the parent
  nothing", "the buffer gained no bytes" are counted assertions with a note beside them.
  `QuietReadsIT` additionally makes the absence a *claim*: `assertNoEdgesTo(parent)`.
- **Await the tee before the story ends.** The forward is fire-and-forget on another thread and the
  framework drains the recording at story end, so an un-awaited forward lands in a later story's
  diagram or in none. Every export is followed by `StoryParent.awaitForward`, which waits for *one
  more* than the story found on entry — which is also what keeps the stories order-independent.
- **`@AfterAll` pins the graph**: `assertEdge` per edge for presence, `assertEdgeCount` for the
  absence half, and `assertOnlyEdgesFrom` for the actor set. A story class that installs a tap and
  pins no edge would silently empty every diagram in the class.
- **Buckets are disjoint.** Each story exports into a repository/workspace pair (or a `service.name`)
  no other story reads, because the catalogue shares one in-memory buffer and there is no
  clear-the-store route on the wire. Keep it that way when adding a story.
- **`TelemetryBootstrapIT` owns the boot.** `UserflowClassOrderer` sorts by fully-qualified class
  name, so `…telemetry.TelemetryBootstrapIT` runs before every `…telemetry.stories.*` class; the
  parent's recording has **no floor**, so anything the launched process posted upstream at startup
  would land in that story's diagram, and its `assertEdgeCount` is the assertion that nothing did.
  Every other story method carries `@UserflowRunsAfter(TelemetryBootstrapIT.class)` to state that as
  a dependency rather than as a coincidence of spelling. The class orderer is installed the one way
  Quarkus permits — the `junit.quarkus.orderer.secondary-orderer` line in `service`'s test
  properties; a local `junit-platform.properties` hard-fails surefire.

### Stated coverage gaps

It is written down rather than papered over, and not claimed as an absence — an
`assertNoEdgesTo` over something this profile switched off would be a claim about the profile.

- **This service's own OTLP self-export.** qits-observability is a producer as well as the receiver,
  and its shipped config points its SDK at *itself*. `StoryProfile` sets
  `quarkus.otel.sdk.disabled=true` for three reasons: the shipped hostname resolves on `qits-net`
  and nowhere else; pointing it at the launched process is **out of reach**, because a
  `@QuarkusIntegrationTest` gets an ephemeral port and a `@TestProfile`'s overrides are computed
  before the process exists; and an exporter flushing on its own schedule would draw arrows into
  whichever story happened to be open. What disabling it buys is the other half — the only thing in
  the process that can post to the parent is the tee, which is what makes `StoryParent`'s structural
  `from` true.

### Running them

Opted in **by name**, not by `skipITs`. The root pom keeps `skipITs=true`, because failsafe has one
run per module and the userflow half of the QA pipeline runs the story classes only:

    ./mvnw verify -DskipITs=false \
      "-Dit.test=TelemetryBootstrapIT,BufferEvictionIT,ParentTierIT,UnreadableExportIT,OperatorInvestigationIT,QuietReadsIT,OneDoorEachIT"

**Add every new story class to `.config/qits/userflow-stories` in the same commit** — one class name
per line, which the `java-service` archetype turns into the verify step's `-Dit.test`. A class that
is not named does not run there, and its story disappears from the published bundle while the build
stays green.
`rm -rf service/target/userstories` before inspecting a run: a renamed story leaves a stale
directory behind and the site index rescans whatever it finds.

That half publishes the reports as the docs bundle `@userflows/qits-observability` — once per
release-request fold now, not per commit, because per-push CI is retired and the QA pipeline runs
for release requests alone. It **gates, like every step of the composed pipeline**: a red story is a
red verdict for the whole fold and holds it at qits-projects' release gate. There is no per-step
exemption to reach for — qits-ci refuses the key outright. What the ordering buys is narrower: the
verify step runs LAST, so by the time a story can fail the build step has already done its work.

## Known broken, not this rollout's to fix

`OtelReceiverIT` reads the query surface with **no identity**, and that surface became
`@RolesAllowed("qits:admin")` in the 2026-08-15 "protect observability APIs" sweep without the IT
moving with it. `skipITs` has hidden it ever since — nothing has run it — so expect 401s the first
time somebody runs `./mvnw verify -Dnative`. The fix is the bearer `TelemetryBootstrapIT` carries
(`StoryTarget.operator()` with the `StoryProfile` key); it is a separate change on purpose.

## What is not ours to change

The gateway's `QitsService.OTEL` constant and its `qits-otel` default host still carry the retired
third name. Reconciling them is the gateway's change, tracked as migration-plan.md §9 items 1 and 9.
