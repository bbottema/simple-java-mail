package org.simplejavamail.otel;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.PointData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;

import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

final class TelemetryTestSdk implements AutoCloseable {
    private static final String METRIC_PREFIX = "simplejavamail.mail.";

    final InMemorySpanExporter spans = InMemorySpanExporter.create();
    final InMemoryMetricReader metrics = InMemoryMetricReader.create();
    final OpenTelemetrySdk sdk;

    TelemetryTestSdk() {
        this(Sampler.alwaysOn());
    }

    TelemetryTestSdk(final Sampler sampler) {
        final SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                .setSampler(sampler)
                .addSpanProcessor(SimpleSpanProcessor.create(spans))
                .build();
        final SdkMeterProvider meterProvider = SdkMeterProvider.builder()
                .registerMetricReader(metrics)
                .build();
        sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(tracerProvider)
                .setMeterProvider(meterProvider)
                .build();
    }

    List<SpanData> sends() {
        return namedSpans("mail.send");
    }

    List<SpanData> submissions() {
        return spans.getFinishedSpanItems().stream()
                .filter(span -> span.getName().startsWith("mail.") && !span.getName().equals("mail.send"))
                .collect(Collectors.toList());
    }

    List<SpanData> namedSpans(final String name) {
        return spans.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals(name))
                .collect(Collectors.toList());
    }

    long sum(final String name) {
        return metrics.collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals(name))
                .flatMap(metric -> metric.getLongSumData().getPoints().stream())
                .mapToLong(point -> point.getValue())
                .sum();
    }

    List<Attributes> metricAttributes() {
        return metrics.collectAllMetrics().stream()
                .flatMap(metric -> metric.getData().getPoints().stream())
                .map(point -> point.getAttributes())
                .collect(Collectors.toList());
    }

    MetricData metric(final String name) {
        return metrics.collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals(name))
                .findFirst()
                .orElseThrow();
    }

    void assertSingleSendMeasurementsUseTheirSpanContexts() {
        final Collection<MetricData> metrics = this.metrics.collectAllMetrics();
        assertSendMeasurementsUse(metrics, sends().get(0).getSpanContext());
        assertSubmissionMeasurementsUse(metrics, submissions().get(0).getSpanContext());
        assertCounts(metrics, 1);
    }

    static void assertSendMeasurementsUse(final Collection<MetricData> metrics, final SpanContext sendContext) {
        for (String name : new String[] {"send.completed", "send.duration", "send.active", "send.phase.duration"}) {
            assertThat(metric(metrics, name).getData().getPoints()).as(name).isNotEmpty()
                    .allSatisfy(point -> assertExemplarsUse(point, sendContext));
        }
    }

    static void assertSubmissionMeasurementsUse(final Collection<MetricData> metrics, final SpanContext submissionContext) {
        for (String name : new String[] {"submission.completed", "submission.duration"}) {
            assertThat(metric(metrics, name).getData().getPoints()).as(name).isNotEmpty()
                    .allSatisfy(point -> assertExemplarsUse(point, submissionContext));
        }
    }

    static void assertExemplarsUse(final PointData point, final SpanContext expected) {
        assertThat(point.getExemplars()).as("sampled exemplars for %s", point.getAttributes()).isNotEmpty()
                .allSatisfy(exemplar -> assertThat(exemplar.getSpanContext()).isEqualTo(expected));
    }

    static void assertCounts(final Collection<MetricData> metrics, final int submissions) {
        assertThat(metrics).extracting(MetricData::getName).containsExactlyInAnyOrder(
                METRIC_PREFIX + "send.completed", METRIC_PREFIX + "send.duration", METRIC_PREFIX + "send.active",
                METRIC_PREFIX + "submission.completed", METRIC_PREFIX + "submission.duration", METRIC_PREFIX + "send.phase.duration");
        assertThat(sum(metrics, "send.completed")).isEqualTo(1);
        assertThat(sum(metrics, "submission.completed")).isEqualTo(submissions);
        assertThat(sum(metrics, "send.active")).isZero();
        assertThat(metrics).allSatisfy(metric -> assertThat(metric.getData().getPoints()).allSatisfy(point ->
                assertThat(point.getAttributes().asMap().keySet()).allSatisfy(key -> assertThat(key.getKey())
                        .isIn("simplejavamail.send.outcome", "simplejavamail.submission.status", "simplejavamail.send.phase", "error.type"))));
    }

    static long sum(final Collection<MetricData> metrics, final String name) {
        return metric(metrics, name).getLongSumData().getPoints().stream().mapToLong(point -> point.getValue()).sum();
    }

    static MetricData metric(final Collection<MetricData> metrics, final String name) {
        // Reuse each collected snapshot: SDK exemplar reservoirs are drained by collection, unlike the cumulative counts.
        return metrics.stream().filter(metric -> metric.getName().equals(METRIC_PREFIX + name)).findFirst().orElseThrow();
    }

    static AttributeKey<Double> durationKey(final String phase) {
        return AttributeKey.doubleKey("simplejavamail.send.phase." + phase + ".duration");
    }

    @Override
    public void close() {
        sdk.close();
    }
}
