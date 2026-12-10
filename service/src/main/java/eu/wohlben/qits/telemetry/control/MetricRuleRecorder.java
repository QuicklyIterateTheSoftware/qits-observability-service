package eu.wohlben.qits.telemetry.control;

import eu.wohlben.qits.telemetry.dto.HistogramData;
import eu.wohlben.qits.telemetry.dto.MetricPoint;
import eu.wohlben.qits.telemetry.rules.Distribution;
import eu.wohlben.qits.telemetry.rules.MetricRule;
import eu.wohlben.qits.telemetry.rules.RulePoint;
import eu.wohlben.qits.telemetry.rules.persistence.MetricRuleStore;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Keeps the history of the series some live rule reads (ticket qits-3215), in {@code
 * metric_rule_point}.
 *
 * <p><b>Ingest never waits on the database</b>, as with the error issues: {@link #offer} is called
 * by the receiver after the buffer append and the live-feed publish, takes one short in-memory lock
 * and returns. It keeps only the points of a series some live rule reads — bucket {@code
 * _service/<application>}, the rule's metric, every {@code where} entry matching — against an
 * in-memory snapshot of the rules ({@link #refreshInterests}), so it never reads the database
 * either. Every {@value #FLUSH_INTERVAL_KEY} (10 s) {@link #flush} writes the window in one batch.
 * At most {@value #MAX_PENDING_KEY} (10000) points wait; the rest are dropped and counted, with a
 * WARN at most once a minute, never an ERROR.
 *
 * <p><b>Seeding.</b> When a rule appears, {@link #seed} copies the matching points the buffer
 * already holds, so the rule evaluates and graphs at once.
 *
 * <p>With no rules database ({@code %dev}) it holds nothing.
 */
@ApplicationScoped
public class MetricRuleRecorder {

  static final String FLUSH_INTERVAL_KEY = "qits.observability.rules.flush-interval";
  static final String MAX_PENDING_KEY = "qits.observability.rules.max-pending";

  private static final long WARN_EVERY_MILLIS = 60_000L;

  private static final Logger LOG = Logger.getLogger(MetricRuleRecorder.class);

  /** What one live rule reads of one bucket. */
  record Interest(String metric, Map<String, String> where) {
    boolean wants(MetricPoint point) {
      return point.name().equals(metric)
          && point.attributes().entrySet().containsAll(where.entrySet());
    }
  }

  @Inject MetricRuleStore store;
  @Inject TelemetryStore buffer;

  @ConfigProperty(name = MAX_PENDING_KEY, defaultValue = "10000")
  int maxPending;

  /** Bucket key → what the live rules read in it. Replaced whole, read without a lock. */
  private volatile Map<String, List<Interest>> interests = Map.of();

  private final Object lock = new Object();
  private final Object flushLock = new Object();
  private List<RulePoint> pending = new ArrayList<>();

  private final AtomicLong dropped = new AtomicLong();
  private final AtomicLong failedFlushes = new AtomicLong();
  private final AtomicLong lastWarnMillis = new AtomicLong(Long.MIN_VALUE);

  void onStart(@Observes StartupEvent event) {
    try {
      refreshInterests();
    } catch (RuntimeException e) {
      warn(() -> "metric rules could not be read at startup: " + e);
    }
  }

  /** Re-reads the live rules into the in-memory snapshot {@link #offer} matches against. */
  public void refreshInterests() {
    if (!store.active()) {
      interests = Map.of();
      return;
    }
    interests = interestsOf(store.rules());
  }

  static Map<String, List<Interest>> interestsOf(List<MetricRule> rules) {
    Map<String, List<Interest>> next = new HashMap<>();
    for (MetricRule rule : rules) {
      if (rule.live() && rule.definition().metric() != null) {
        next.computeIfAbsent(rule.sourceKey(), k -> new ArrayList<>())
            .add(new Interest(rule.definition().metric(), rule.definition().where()));
      }
    }
    next.replaceAll((k, v) -> List.copyOf(v));
    return Map.copyOf(next);
  }

  /**
   * Keeps the points of a decoded batch that some live rule reads. Returns at once, never throws,
   * never touches the database.
   */
  public void offer(List<MetricPoint> points) {
    try {
      Map<String, List<Interest>> wanted = interests;
      if (points.isEmpty() || wanted.isEmpty()) {
        return;
      }
      List<RulePoint> kept = new ArrayList<>();
      for (MetricPoint point : points) {
        String sourceKey = TelemetryStore.keyFor(point.resourceAttributes());
        List<Interest> forSource = wanted.get(sourceKey);
        if (forSource == null) {
          continue;
        }
        for (Interest interest : forSource) {
          if (interest.wants(point)) {
            kept.add(toRulePoint(sourceKey, point));
            break;
          }
        }
      }
      if (kept.isEmpty()) {
        return;
      }
      int over = 0;
      synchronized (lock) {
        for (RulePoint point : kept) {
          if (pending.size() >= maxPending) {
            over++;
          } else {
            pending.add(point);
          }
        }
      }
      if (over > 0) {
        dropped.addAndGet(over);
        warn(
            () ->
                "metric-rule window is full at "
                    + maxPending
                    + " points: "
                    + dropped.get()
                    + " points dropped so far");
      }
    } catch (RuntimeException e) {
      warn(() -> "metric-rule recording skipped a batch: " + e);
    }
  }

  /** The scheduled flush. {@code %test} switches it off and calls {@link #flush} itself. */
  @Scheduled(
      identity = "metric-rule-point-flush",
      every = "${" + FLUSH_INTERVAL_KEY + ":10s}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void scheduledFlush() {
    flush();
  }

  /** Writes the pending points in one batch; never throws. Answers how many the window held. */
  public int flush() {
    synchronized (flushLock) {
      List<RulePoint> window;
      synchronized (lock) {
        if (pending.isEmpty()) {
          return 0;
        }
        window = pending;
        pending = new ArrayList<>();
      }
      try {
        store.insertPoints(window);
      } catch (RuntimeException e) {
        failedFlushes.incrementAndGet();
        warn(() -> "metric-rule flush failed and dropped " + window.size() + " points: " + e);
      }
      return window.size();
    }
  }

  /**
   * Copies what the buffer holds of each rule's series into storage (a seed and a flush may carry
   * the same point; the store keeps one). Answers how many points were new.
   */
  public int seed(List<MetricRule> rules) {
    if (!store.active()) {
      return 0;
    }
    List<RulePoint> points = new ArrayList<>();
    for (MetricRule rule : rules) {
      if (!rule.live()) {
        continue;
      }
      String sourceKey = rule.sourceKey();
      for (List<MetricPoint> series :
          buffer.metricHistoryIn(
              sourceKey, rule.definition().metric(), rule.definition().where())) {
        for (MetricPoint point : series) {
          points.add(toRulePoint(sourceKey, point));
        }
      }
    }
    return points.isEmpty() ? 0 : store.insertPoints(points);
  }

  /** Points waiting for the next flush. */
  public int pendingPoints() {
    synchronized (lock) {
      return pending.size();
    }
  }

  /** Points dropped because the window was full. */
  public long droppedPoints() {
    return dropped.get();
  }

  /** A buffered point as a rule keeps it; its time is its own, or the ingest stamp without one. */
  static RulePoint toRulePoint(String sourceKey, MetricPoint point) {
    Instant at =
        (point.epochNanos() != 0
                ? Instant.ofEpochSecond(0, point.epochNanos())
                : Instant.ofEpochMilli(point.receivedAtMillis()))
            .truncatedTo(ChronoUnit.MICROS);
    return new RulePoint(
        sourceKey,
        point.seriesKey(),
        at,
        point.name(),
        point.attributes(),
        point.type(),
        point.temporality(),
        point.value(),
        distribution(point.histogram()));
  }

  private static Distribution distribution(HistogramData h) {
    if (h == null) {
      return null;
    }
    if (h.scale() == null) {
      return Distribution.explicit(h.count(), h.sum(), h.min(), h.max(), h.bounds(), h.counts());
    }
    HistogramData.Buckets positive = h.positive();
    HistogramData.Buckets negative = h.negative();
    return Distribution.exponential(
        h.count(),
        h.sum(),
        h.min(),
        h.max(),
        h.scale(),
        h.zeroCount() == null ? 0L : h.zeroCount(),
        positive == null ? 0 : positive.offset(),
        positive == null ? List.of() : positive.counts(),
        negative == null ? 0 : negative.offset(),
        negative == null ? List.of() : negative.counts());
  }

  /** WARN, at most once a minute. Never ERROR. */
  private void warn(Supplier<String> message) {
    long now = System.currentTimeMillis();
    long last = lastWarnMillis.get();
    if (last != Long.MIN_VALUE && now - last < WARN_EVERY_MILLIS) {
      return;
    }
    if (lastWarnMillis.compareAndSet(last, now)) {
      LOG.warn(message.get());
    }
  }
}
