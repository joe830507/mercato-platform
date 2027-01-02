package io.github.joe830507.mercato.libs.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;

class ConsumerTracingTest {

    private static final String TRACE = "0af7651916cd43dd8448eb211c80319c";
    private static final String PARENT = "b7ad6b7169203331";
    private static final String PREFIX = "00-" + TRACE + "-" + PARENT + "-";
    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    private final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder()
                    .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build())
            .build();
    private final Tracer tracer = sdk.getTracer("test");
    private final ConsumerTracing tracing = new ConsumerTracing(sdk);
    private final Map<String, String> previous = MDC.getCopyOfContextMap();

    @AfterEach
    void close() {
        MDC.setContextMap(previous);
        sdk.close();
    }

    @Test
    void handlerSpansContinueTheConsumerAndItsRemoteParent() {
        MDC.clear();
        tracing.consume(event(PREFIX + "01"), () -> {
            SpanContext current = Span.current().getSpanContext();
            assertThat(MDC.get("correlation_id")).isEqualTo("order");
            assertThat(MDC.get("traceId")).isEqualTo(TRACE);
            assertThat(MDC.get("spanId")).isEqualTo(current.getSpanId());
            tracer.spanBuilder("handler").startSpan().end();
        });
        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
        var spans = exporter.getFinishedSpanItems();
        assertThat(spans).hasSize(2);
        var consumer = spans.getLast();
        assertThat(consumer.getKind()).isEqualTo(SpanKind.CONSUMER);
        assertThat(consumer.getTraceId()).isEqualTo(TRACE);
        assertThat(consumer.getParentSpanId()).isEqualTo(PARENT);
        assertThat(consumer.getParentSpanContext().isRemote()).isTrue();
        assertThat(spans.getFirst().getParentSpanId()).isEqualTo(consumer.getSpanId());
        assertThat(spans.getFirst().getTraceId()).isEqualTo(TRACE);
    }

    @Test
    void unsampledParentStillCreatesALocalChildWithoutExport() {
        tracing.consume(event(PREFIX + "00"), () -> {
            SpanContext current = Span.current().getSpanContext();
            assertThat(current.getTraceId()).isEqualTo(TRACE);
            assertThat(current.getSpanId()).isNotEqualTo(PARENT);
            assertThat(current.isRemote()).isFalse();
            assertThat(current.isSampled()).isFalse();
        });
        assertThat(exporter.getFinishedSpanItems()).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  ", "broken", PREFIX + "zz", "ff-" + TRACE + "-" + PARENT + "-01",
            "00-00000000000000000000000000000000-" + PARENT + "-01",
            "00-" + TRACE + "-0000000000000000-01"})
    void failedDeliveryThenInvalidHeadersAreIsolatedFromEachOtherAndThePoller(String header) {
        Span poller = tracer.spanBuilder("poll").startSpan();
        Map<String, String> outer = Map.of("correlation_id", "outer", "traceId", "old", "other", "value");
        try (Scope ignored = poller.makeCurrent()) {
            Context before = Context.current();
            MDC.setContextMap(outer);
            var failure = new IllegalStateException("failed");
            assertThatThrownBy(() -> tracing.consume(event(PREFIX + "01"), () -> {
                MDC.put("leak", "failed");
                throw failure;
            })).isSameAs(failure);
            assertThat(Context.current()).isSameAs(before);
            assertThat(MDC.getCopyOfContextMap()).isEqualTo(outer);
            for (int i = 0; i < 2; i++) {
                tracing.consume(event(header), () -> {
                    assertThat(MDC.get("leak")).isNull();
                    assertThat(Span.current().getSpanContext().isValid()).isTrue();
                    MDC.put("leak", "succeeded");
                });
                assertThat(Context.current()).isSameAs(before);
                assertThat(MDC.getCopyOfContextMap()).isEqualTo(outer);
            }
            var spans = exporter.getFinishedSpanItems();
            assertThat(spans).hasSize(3);
            assertThat(spans.getFirst().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(spans.subList(1, 3)).allSatisfy(span -> {
                assertThat(span.getParentSpanContext().isValid()).isFalse();
                assertThat(span.getTraceId()).isNotIn(TRACE, poller.getSpanContext().getTraceId());
            });
            assertThat(spans.get(1).getTraceId()).isNotEqualTo(spans.get(2).getTraceId());
        } finally {
            poller.end();
        }
    }

    private static OutboxEvent event(String traceparent) {
        OutboxEvent event = mock(OutboxEvent.class);
        when(event.traceparent()).thenReturn(traceparent);
        when(event.topic()).thenReturn("orders");
        when(event.correlationId()).thenReturn("order");
        return event;
    }
}
