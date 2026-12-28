package io.github.joe830507.mercato.libs.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.UnsynchronizedAppenderBase;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.logs.LogRecordBuilder;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.context.Context;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.event.KeyValuePair;

/**
 * Bridges Logback events to the Spring-managed OpenTelemetry {@code LogsBridge} so structured logs
 * (including {@code ERROR} alerts, MDC attributes such as {@code correlation_id}, and active trace
 * context) are exported over OTLP without requiring alpha instrumentation dependencies.
 */
public class OtlpLogbackAppender extends UnsynchronizedAppenderBase<ILoggingEvent> {

    private static final String OTEL_INTERNAL_LOGGER_PREFIX = "io.opentelemetry.";

    private static final AtomicReference<OpenTelemetry> INSTALLED_OPEN_TELEMETRY =
            new AtomicReference<>();

    /** Installs the application's {@link OpenTelemetry} instance for log export. */
    public static void install(OpenTelemetry openTelemetry) {
        INSTALLED_OPEN_TELEMETRY.set(openTelemetry);
    }

    /**
     * Uninstalls {@code expected} only if it is still the active {@link OpenTelemetry} instance.
     * Prevents a shutting-down {@code ApplicationContext} from clearing a newer context's SDK.
     */
    public static boolean uninstall(OpenTelemetry expected) {
        return INSTALLED_OPEN_TELEMETRY.compareAndSet(expected, null);
    }

    /** Returns the currently installed {@link OpenTelemetry} instance, or {@code null} if unset. */
    public static OpenTelemetry installed() {
        return INSTALLED_OPEN_TELEMETRY.get();
    }

    @Override
    protected void append(ILoggingEvent event) {
        OpenTelemetry otel = INSTALLED_OPEN_TELEMETRY.get();
        if (otel == null || event == null) {
            return;
        }
        String loggerName = event.getLoggerName();
        if (loggerName != null && loggerName.startsWith(OTEL_INTERNAL_LOGGER_PREFIX)) {
            return;
        }

        Instant timestamp = event.getInstant() != null
                ? event.getInstant()
                : Instant.ofEpochMilli(event.getTimeStamp());

        LogRecordBuilder record = otel.getLogsBridge()
                .get(loggerName != null ? loggerName : "root")
                .logRecordBuilder()
                .setTimestamp(timestamp)
                .setObservedTimestamp(Instant.now())
                .setContext(Context.current())
                .setSeverity(mapSeverity(event.getLevel()))
                .setSeverityText(event.getLevel() != null ? event.getLevel().levelStr : "INFO")
                .setBody(event.getFormattedMessage());

        if (loggerName != null) {
            record.setAttribute("logger.name", loggerName);
        }
        if (event.getThreadName() != null) {
            record.setAttribute("thread.name", event.getThreadName());
        }

        Map<String, String> mdc = event.getMDCPropertyMap();
        if (mdc != null && !mdc.isEmpty()) {
            for (Map.Entry<String, String> entry : mdc.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    record.setAttribute(entry.getKey(), entry.getValue());
                }
            }
        }

        List<KeyValuePair> keyValuePairs = event.getKeyValuePairs();
        if (keyValuePairs != null && !keyValuePairs.isEmpty()) {
            for (KeyValuePair kv : keyValuePairs) {
                if (kv.key != null && kv.value != null) {
                    record.setAttribute(kv.key, String.valueOf(kv.value));
                }
            }
        }

        if (event.getThrowableProxy() instanceof ThrowableProxy throwableProxy
                && throwableProxy.getThrowable() != null) {
            record.setException(throwableProxy.getThrowable());
        }

        record.emit();
    }

    private static Severity mapSeverity(Level level) {
        if (level == null) {
            return Severity.UNDEFINED_SEVERITY_NUMBER;
        }
        return switch (level.toInt()) {
            case Level.ERROR_INT -> Severity.ERROR;
            case Level.WARN_INT -> Severity.WARN;
            case Level.INFO_INT -> Severity.INFO;
            case Level.DEBUG_INT -> Severity.DEBUG;
            case Level.TRACE_INT -> Severity.TRACE;
            default -> Severity.UNDEFINED_SEVERITY_NUMBER;
        };
    }
}
