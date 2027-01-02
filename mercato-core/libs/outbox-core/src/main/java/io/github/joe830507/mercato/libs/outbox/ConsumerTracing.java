package io.github.joe830507.mercato.libs.outbox;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.util.List;
import java.util.Map;
import org.slf4j.MDC;

final class ConsumerTracing {

    private static final TextMapGetter<OutboxEvent> HEADERS = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(OutboxEvent event) {
            return List.of("traceparent");
        }

        @Override
        public String get(OutboxEvent event, String key) {
            return "traceparent".equals(key) ? event.traceparent() : null;
        }
    };

    private final Tracer tracer;

    ConsumerTracing(OpenTelemetry telemetry) {
        tracer = telemetry.getTracer("mercato-outbox-core");
    }

    void consume(OutboxEvent event, Runnable delivery) {
        // Extraction returns its input on missing or malformed headers. Never inherit the poller.
        Context parent = W3CTraceContextPropagator.getInstance().extract(Context.root(), event, HEADERS);
        Map<String, String> previous = MDC.getCopyOfContextMap();
        Span span = tracer.spanBuilder("process " + event.topic())
                .setSpanKind(SpanKind.CONSUMER)
                .setParent(parent)
                .startSpan();
        try (Scope ignored = parent.with(span).makeCurrent()) {
            MDC.clear();
            MDC.put("correlation_id", event.correlationId());
            if (span.getSpanContext().isValid()) {
                MDC.put("traceId", span.getSpanContext().getTraceId());
                MDC.put("spanId", span.getSpanContext().getSpanId());
            }
            delivery.run();
        } catch (RuntimeException | Error failure) {
            span.setStatus(StatusCode.ERROR);
            throw failure;
        } finally {
            try {
                span.end();
            } finally {
                if (previous == null) {
                    MDC.clear();
                } else {
                    MDC.setContextMap(previous);
                }
            }
        }
    }
}
