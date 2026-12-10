package eu.wohlben.qits.telemetry.api;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.telemetry.control.TelemetryClock;
import eu.wohlben.qits.telemetry.control.TelemetryFilter;
import eu.wohlben.qits.telemetry.control.TelemetryQueryService;
import eu.wohlben.qits.telemetry.control.TelemetryRecordSearch;
import eu.wohlben.qits.telemetry.dto.TelemetryErrorGroupDto;
import eu.wohlben.qits.telemetry.dto.TelemetryLogDto;
import eu.wohlben.qits.telemetry.dto.TelemetryMetricDto;
import eu.wohlben.qits.telemetry.dto.TelemetryMetricSeriesDto;
import eu.wohlben.qits.telemetry.dto.TelemetrySourceDto;
import eu.wohlben.qits.telemetry.dto.TelemetrySpanDto;
import eu.wohlben.qits.telemetry.dto.TelemetryStoreStateDto;
import eu.wohlben.qits.telemetry.dto.TelemetryStreamFrame;
import eu.wohlben.qits.telemetry.dto.TelemetryTraceDto;
import eu.wohlben.qits.telemetry.dto.TelemetryTraceSummaryDto;
import eu.wohlben.qits.telemetry.error.BadRequestException;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.enums.SchemaType;
import org.eclipse.microprofile.openapi.annotations.media.Schema;

/**
 * The telemetry query surface: read-only JSON over {@link TelemetryQueryService}, for the UI and
 * the qits CLI.
 *
 * <p><strong>Naming a bucket.</strong> Two ways, mutually exclusive, {@code ?source=} winning:
 *
 * <ul>
 *   <li>{@code ?source=<key>} — a key handed out by {@link #sources()}, passed back verbatim. The
 *       key is opaque; do not construct one. This is the only way to reach the buckets keyed on
 *       {@code service.name}, which is where every platform process's telemetry lands.
 *   <li>{@code ?repositoryId=&workspaceId=} — the original workspace lens, unchanged.
 * </ul>
 *
 * <p>The repository and the workspace are <em>scope</em>, not containment: this context owns
 * neither, and buckets telemetry by the string ids an exporter stamped into its resource
 * attributes. So they arrive as filters rather than as path segments of another context's
 * aggregate — {@code traceId} stays in the path because it is the identity of the thing being
 * fetched.
 *
 * <p><strong>An unknown bucket is empty, not a 404.</strong> An unknown source key, an unknown
 * workspace pair and a bucket the eviction emptied all answer 200 with nothing in it, because the
 * store cannot tell them apart and neither should this. What makes them distinguishable is {@link
 * #sources()} and {@link #store()}: whether the key is listed, and what the buffer has dropped. A
 * screen that reads those two can name its empty state; one that guesses from an empty list cannot.
 *
 * <p><strong>Everything that lists is bounded.</strong> {@code ?limit=} defaults to {@value
 * #DEFAULT_LIMIT} and is refused above {@value #MAX_LIMIT} rather than quietly clamped — a caller
 * that asked for more than it can have should hear so. The envelopes carry {@code total} and {@code
 * truncated} beside the items so a screen can say "showing 200 of 1,841".
 *
 * <p>Nothing here is an authorization boundary: an unknown or foreign scope selects a bucket that
 * is simply empty.
 */
@Path("/telemetry")
@Produces(MediaType.APPLICATION_JSON)
@jakarta.annotation.security.RolesAllowed({
  "qits:admin",
  "qits:admin-agent",
  "qits:desk-admin",
  "qits:agent"
})
public class WorkspaceTelemetryController {

  /** What a list answers with when the caller does not choose. */
  static final int DEFAULT_LIMIT = 200;

  /** The most any list will answer with. Above this is a 400, not a silent trim. */
  static final int MAX_LIMIT = 1000;

  @Inject TelemetryQueryService queryService;
  @Inject TelemetryClock clock;

  /**
   * The buffer's own state. Everything a screen needs to say what it is showing: when the buffer
   * started, what it caps at, how many sources it holds and what it has thrown away.
   */
  @GET
  @Path("/store")
  @Operation(operationId = "getTelemetryStore")
  public TelemetryStoreStateDto store() {
    return queryService.storeState();
  }

  public static record ListTelemetrySourcesRequest() {
    @Schema(name = "ListTelemetrySourcesResponse")
    public record Response(List<TelemetrySourceDto> sources) {}
  }

  /** Every bucket in the buffer. The {@code key} of each is what {@code ?source=} takes. */
  @GET
  @Path("/sources")
  @Operation(operationId = "listTelemetrySources")
  public ListTelemetrySourcesRequest.Response sources() {
    return new ListTelemetrySourcesRequest.Response(queryService.sources());
  }

  public static record ListTelemetryErrorsRequest() {
    @Schema(name = "ListTelemetryErrorsResponse")
    public record Response(List<TelemetryErrorGroupDto> groups, int total, boolean truncated) {}
  }

  @GET
  @Path("/errors")
  @Operation(operationId = "listTelemetryErrors")
  public ListTelemetryErrorsRequest.Response errors(
      @QueryParam("source") String source,
      @QueryParam("repositoryId") String repoId,
      @QueryParam("workspaceId") String workspaceId,
      @QueryParam("service") String service,
      @QueryParam("sinceMinutes") Integer sinceMinutes,
      @QueryParam("limit") @DefaultValue("" + DEFAULT_LIMIT) int limit) {
    TelemetryQueryService.Page<TelemetryErrorGroupDto> page =
        queryService.errorsIn(
            TelemetryQueryService.sourceKey(source, repoId, workspaceId),
            service,
            sinceMinutes,
            checkedLimit(limit));
    return new ListTelemetryErrorsRequest.Response(page.items(), page.total(), page.truncated());
  }

  public static record ListTelemetryTracesRequest() {
    @Schema(name = "ListTelemetryTracesResponse")
    public record Response(List<TelemetryTraceSummaryDto> traces, int total, boolean truncated) {}
  }

  /**
   * The trace list: one row per buffered trace, newest-first by default. {@code sort=duration}
   * flips it to the slowest-first lens; anything else means {@code recent}, matching {@code
   * slow-spans}' long-standing coercion rather than inventing a second spelling.
   */
  @GET
  @Path("/traces")
  @Operation(operationId = "listTelemetryTraces")
  public ListTelemetryTracesRequest.Response traces(
      @QueryParam("source") String source,
      @QueryParam("repositoryId") String repoId,
      @QueryParam("workspaceId") String workspaceId,
      @QueryParam("service") String service,
      @QueryParam("thresholdMs") @DefaultValue("0") long thresholdMs,
      @QueryParam("sinceMinutes") Integer sinceMinutes,
      @QueryParam("sort") @DefaultValue("recent") String sort,
      @QueryParam("limit") @DefaultValue("" + DEFAULT_LIMIT) int limit) {
    TelemetryQueryService.Page<TelemetryTraceSummaryDto> page =
        queryService.tracesIn(
            TelemetryQueryService.sourceKey(source, repoId, workspaceId),
            service,
            thresholdMs,
            sinceMinutes,
            "duration".equalsIgnoreCase(sort)
                ? TelemetryQueryService.SpanSort.DURATION
                : TelemetryQueryService.SpanSort.RECENT,
            checkedLimit(limit));
    return new ListTelemetryTracesRequest.Response(page.items(), page.total(), page.truncated());
  }

  public static record GetTelemetryTraceRequest() {
    @Schema(name = "GetTelemetryTraceResponse")
    public record Response(TelemetryTraceDto trace) {}
  }

  /**
   * One trace's spans and correlated logs. An id that was never seen and one whose spans were
   * evicted both answer an empty trace — read {@code store.evictedSpans} to tell a screen which
   * halves of that sentence it is allowed to say.
   */
  @GET
  @Path("/traces/{traceId}")
  @Operation(operationId = "getTelemetryTrace")
  public GetTelemetryTraceRequest.Response trace(
      @QueryParam("source") String source,
      @QueryParam("repositoryId") String repoId,
      @QueryParam("workspaceId") String workspaceId,
      @PathParam("traceId") String traceId) {
    return new GetTelemetryTraceRequest.Response(
        queryService.traceIn(
            TelemetryQueryService.sourceKey(source, repoId, workspaceId), traceId));
  }

  public static record ListSlowSpansRequest() {
    @Schema(name = "ListSlowSpansResponse")
    public record Response(List<TelemetrySpanDto> spans, int total, boolean truncated) {}
  }

  @GET
  @Path("/slow-spans")
  @Operation(operationId = "listSlowSpans")
  public ListSlowSpansRequest.Response slowSpans(
      @QueryParam("source") String source,
      @QueryParam("repositoryId") String repoId,
      @QueryParam("workspaceId") String workspaceId,
      @QueryParam("service") String service,
      @QueryParam("thresholdMs") @DefaultValue("500") long thresholdMs,
      @QueryParam("sinceMinutes") Integer sinceMinutes,
      @QueryParam("sort") @DefaultValue("duration") String sort,
      @QueryParam("limit") @DefaultValue("" + DEFAULT_LIMIT) int limit) {
    TelemetryQueryService.SpanSort spanSort =
        "recent".equalsIgnoreCase(sort)
            ? TelemetryQueryService.SpanSort.RECENT
            : TelemetryQueryService.SpanSort.DURATION;
    TelemetryQueryService.Page<TelemetrySpanDto> page =
        queryService.slowSpansIn(
            TelemetryQueryService.sourceKey(source, repoId, workspaceId),
            service,
            thresholdMs,
            sinceMinutes,
            spanSort,
            checkedLimit(limit));
    return new ListSlowSpansRequest.Response(page.items(), page.total(), page.truncated());
  }

  public static record SearchTelemetryLogsRequest() {
    @Schema(name = "SearchTelemetryLogsResponse")
    public record Response(List<TelemetryLogDto> logs, int total, boolean truncated) {}
  }

  /**
   * The log tail, oldest-first. {@code query} matches the body <em>and</em> the severity text,
   * case-insensitively — searching "error" finds ERROR-severity records, which surprises anyone who
   * was not told. When the answer is bounded it keeps the newest matches: a tail wants the end.
   *
   * <p>{@code minSeverity} is the severity band, by name ({@code TRACE}…{@code FATAL}) or by a raw
   * OTel number, and it is a <em>floor</em>: {@code WARN} answers warnings and worse. It is a
   * parameter rather than something a screen does to the answer because this endpoint truncates —
   * filtering a page already cut to 200 would show "the errors among the last 200 records" while
   * reading as "the last 200 errors". An unrecognised value is a 400, because a severity filter
   * that silently stopped filtering is the one wrong answer this endpoint must never give. Records
   * carrying no severity at all are excluded whenever a floor is named.
   *
   * <p><strong>Without a source and without the workspace pair it reads every source</strong>,
   * merged by record time into one tail (qits-2534); {@code service} then narrows it to one
   * service. Each line names its {@code source}, so it can open its trace. {@code traceId} keeps
   * one trace's lines (qits-2535).
   *
   * <p>{@code fingerprint} keeps the lines of one error issue: an exact match on the {@code
   * qits.error.fingerprint} attribute the receiver stamps at ingest (epic qits-2538), ANDed with
   * the other params. A value that is not 32 lower-case hex characters is a 400.
   */
  @GET
  @Path("/logs")
  @Operation(operationId = "searchTelemetryLogs")
  public SearchTelemetryLogsRequest.Response logs(
      @QueryParam("source") String source,
      @QueryParam("repositoryId") String repoId,
      @QueryParam("workspaceId") String workspaceId,
      @QueryParam("query") String query,
      @QueryParam("service") String service,
      @QueryParam("minSeverity") String minSeverity,
      @QueryParam("traceId") String traceId,
      @QueryParam("fingerprint") String fingerprint,
      @QueryParam("sinceMinutes") Integer sinceMinutes,
      @QueryParam("limit") @DefaultValue("" + DEFAULT_LIMIT) int limit) {
    TelemetryQueryService.Page<TelemetryLogDto> page =
        queryService.searchLogsIn(
            TelemetryQueryService.logSourceKey(source, repoId, workspaceId),
            query,
            sinceMinutes,
            service,
            TelemetryQueryService.severityFloor(minSeverity),
            traceId,
            TelemetryQueryService.fingerprintFilter(fingerprint),
            checkedLimit(limit));
    return new SearchTelemetryLogsRequest.Response(page.items(), page.total(), page.truncated());
  }

  public static record ListTelemetryMetricsRequest() {
    @Schema(name = "ListTelemetryMetricsResponse")
    public record Response(List<TelemetryMetricDto> metrics) {}
  }

  /**
   * The latest point of every metric series, with its type, temporality and — for a histogram —
   * its buckets. No {@code limit}: one point per series, and the series count is capped, so this
   * answer is already bounded. The history behind each point is {@link #metricSeries}.
   */
  @GET
  @Path("/metrics")
  @Operation(operationId = "listTelemetryMetrics")
  public ListTelemetryMetricsRequest.Response metrics(
      @QueryParam("source") String source,
      @QueryParam("repositoryId") String repoId,
      @QueryParam("workspaceId") String workspaceId,
      @QueryParam("service") String service,
      @QueryParam("name") String name) {
    return new ListTelemetryMetricsRequest.Response(
        queryService.metricsIn(
            TelemetryQueryService.sourceKey(source, repoId, workspaceId), name, service));
  }

  public static record ListTelemetryMetricSeriesRequest() {
    @Schema(name = "ListTelemetryMetricSeriesResponse")
    public record Response(List<TelemetryMetricSeriesDto> series) {}
  }

  /**
   * The buffered history of one metric: every series of {@code name} in the bucket, each with its
   * points oldest first ({@code qits.telemetry.max-points-per-series} at most, fewer once the byte
   * budget has trimmed it — never fewer than the latest). {@code attr=key=value}, repeatable,
   * keeps the series whose attributes hold every pair; none keeps every series of the metric.
   * {@code service} narrows as on {@link #metrics}. A missing {@code name} or an {@code attr} that
   * is not {@code key=value} is a 400. An unknown bucket or metric is an empty list.
   */
  @GET
  @Path("/metrics/series")
  @Operation(operationId = "listTelemetryMetricSeries")
  public ListTelemetryMetricSeriesRequest.Response metricSeries(
      @QueryParam("source") String source,
      @QueryParam("repositoryId") String repoId,
      @QueryParam("workspaceId") String workspaceId,
      @QueryParam("service") String service,
      @QueryParam("name") String name,
      @QueryParam("attr") List<String> attr) {
    return new ListTelemetryMetricSeriesRequest.Response(
        queryService.metricSeriesIn(
            TelemetryQueryService.sourceKey(source, repoId, workspaceId), name, service, attr));
  }

  /**
   * The body of a records search. {@code subscribe} is the live subscribe frame's groups, verbatim;
   * {@code since} / {@code until} are ISO-8601 instants; {@code source} is a key from {@link
   * #sources()}, or absent for every source.
   */
  @Schema(name = "SearchTelemetryRecordsRequest")
  public static record SearchTelemetryRecordsRequest(
      @Schema(
              type = SchemaType.ARRAY,
              implementation = Object.class,
              description =
                  "The groups of a live subscribe frame, exactly as README \"The live stream\""
                      + " defines them: [{\"conditions\": [{\"field\", \"op\", \"value\","
                      + " \"key\"?}]}]. Groups OR, conditions AND; [] matches nothing.",
              required = true)
          JsonNode subscribe,
      @Schema(
              description = "Inclusive lower bound, an ISO-8601 instant. Absent: no lower bound.",
              format = "date-time")
          String since,
      @Schema(
              description = "Inclusive upper bound, an ISO-8601 instant. Absent: now.",
              format = "date-time")
          String until,
      @Schema(description = "At most this many records, 1..1000. Absent: 200.") Integer limit,
      @Schema(description = "A key from /telemetry/sources. Absent: every source.")
          String source) {

    @Schema(name = "SearchTelemetryRecordsResponse")
    public record Response(
        List<TelemetryStreamFrame> records, boolean truncated, Instant bufferedSince) {}
  }

  /**
   * The live stream asked about the past: every buffered log, span and metric point the {@code
   * subscribe} groups match with its own timestamp (log time, span start, metric point time) inside
   * {@code [since, until]}, both ends inclusive, as the live stream's frames. A POST because the
   * body is the filter; it changes nothing.
   *
   * <p>The filter is read by the code that reads the socket's subscribe frame and matched by the
   * method the live feed calls, so a filter means one thing live and searched. An unreadable one is
   * a 400 naming what is wrong, worded as the socket's {@code {"error": …}}.
   *
   * <p>A metric is found only by its <em>latest</em> point: the buffer replaces each series' point
   * in place, so a series that reported in the window and again after it is not in the answer.
   *
   * <p>When more than {@code limit} match, the newest {@code limit} are kept and returned oldest
   * first, with {@code truncated} set. {@code bufferedSince} is the ingest stamp of the oldest record
   * the searched sources still hold (null when they hold nothing): before it the buffer has
   * forgotten, so an empty answer there proves nothing.
   *
   * <p>Defaults: no {@code since} searches everything still buffered, no {@code until} is now, no
   * {@code limit} is {@value #DEFAULT_LIMIT}. A limit outside 1..{@value #MAX_LIMIT}, an instant
   * that does not parse, or {@code since} after {@code until} is a 400.
   */
  @POST
  @Path("/records/search")
  @Operation(operationId = "searchTelemetryRecords")
  @Consumes(MediaType.APPLICATION_JSON)
  public SearchTelemetryRecordsRequest.Response searchRecords(
      SearchTelemetryRecordsRequest request) {
    if (request == null) {
      throw new BadRequestException("a body is required: {\"subscribe\": [...]}");
    }
    TelemetryFilter filter;
    try {
      filter = TelemetryFilter.parseGroups(request.subscribe());
    } catch (IllegalArgumentException unreadable) {
      throw new BadRequestException("unreadable filter: " + unreadable.getMessage());
    }
    Instant since = instant("since", request.since());
    Instant until = instant("until", request.until());
    if (until == null) {
      until = clock.now();
    }
    if (since != null && since.isAfter(until)) {
      throw new BadRequestException("since must not be after until");
    }
    int limit = checkedLimit(request.limit() == null ? DEFAULT_LIMIT : request.limit());
    TelemetryRecordSearch.Result result =
        queryService.searchRecords(filter, request.source(), since, until, limit);
    return new SearchTelemetryRecordsRequest.Response(
        result.records(), result.truncated(), result.bufferedSince());
  }

  private static Instant instant(String name, String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Instant.parse(value);
    } catch (DateTimeParseException unreadable) {
      throw new BadRequestException(name + " must be an ISO-8601 instant, got '" + value + "'");
    }
  }

  private static int checkedLimit(int limit) {
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new BadRequestException("limit must be between 1 and " + MAX_LIMIT);
    }
    return limit;
  }
}
