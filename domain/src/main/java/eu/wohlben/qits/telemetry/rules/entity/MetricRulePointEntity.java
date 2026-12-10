package eu.wohlben.qits.telemetry.rules.entity;

import eu.wohlben.qits.db.exposure.Technical;
import eu.wohlben.qits.telemetry.rules.Distribution;
import eu.wohlben.qits.telemetry.rules.RulePoint;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;

/**
 * A row of {@code metric_rule_point} (V2): one point of a series some live rule reads. Written only
 * by the store's batched native insert, so this mapping is the read side.
 */
@Technical(
    reason =
        "the raw history rules are evaluated over; a reader sees it only aggregated, as"
            + " getMetricRule's points, and the buffered points through listTelemetryMetricSeries")
@Entity
@Table(name = "metric_rule_point")
@IdClass(MetricRulePointEntity.Key.class)
public class MetricRulePointEntity {

  @Id
  @Column(name = "source_key", columnDefinition = "text")
  public String sourceKey;

  @Id
  @Column(name = "series_key", columnDefinition = "text")
  public String seriesKey;

  @Id
  @Column(name = "observed_at")
  public Instant observedAt;

  @Column(name = "metric", nullable = false, columnDefinition = "text")
  public String metric;

  @Column(name = "attributes", nullable = false, columnDefinition = "jsonb")
  public String attributes;

  @Column(name = "metric_type", nullable = false, length = 32)
  public String metricType;

  @Column(name = "temporality", length = 16)
  public String temporality;

  @Column(name = "value")
  public Double value;

  @Column(name = "histogram", columnDefinition = "jsonb")
  public String histogram;

  public RulePoint toPoint() {
    return new RulePoint(
        sourceKey,
        seriesKey,
        observedAt,
        metric,
        RulePoint.attributesFromJson(attributes),
        metricType,
        temporality,
        value == null ? 0d : value,
        Distribution.fromJson(histogram));
  }

  /** The composite key: one row per bucket, series and instant. */
  public static class Key implements Serializable {
    public String sourceKey;
    public String seriesKey;
    public Instant observedAt;

    public Key() {}

    @Override
    public boolean equals(Object other) {
      return other instanceof Key key
          && Objects.equals(sourceKey, key.sourceKey)
          && Objects.equals(seriesKey, key.seriesKey)
          && Objects.equals(observedAt, key.observedAt);
    }

    @Override
    public int hashCode() {
      return Objects.hash(sourceKey, seriesKey, observedAt);
    }
  }
}
