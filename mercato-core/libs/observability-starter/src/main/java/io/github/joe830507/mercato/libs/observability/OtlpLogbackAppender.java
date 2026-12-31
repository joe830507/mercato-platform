package io.github.joe830507.mercato.libs.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.UnsynchronizedAppenderBase;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.logs.LogRecordBuilder;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.context.Context;
import java.sql.SQLException;
import java.util.Map;
import org.slf4j.event.KeyValuePair;

/**
 * Hands Logback events to the OpenTelemetry SDK, which queues them and exports them from its own thread.
 * The queue is bounded and drops records when it is full, so an unreachable or slow log backend neither
 * blocks the logging thread nor grows memory without limit. Each record is also limited in size.
 *
 * <p>Message, exception messages, MDC and key-value pairs are redacted by {@link LogRedactor}.
 */
final class OtlpLogbackAppender extends UnsynchronizedAppenderBase<ILoggingEvent> {

    static final String NAME = "OTEL";

    static final int MAX_BODY_LENGTH = 8_192;
    static final int MAX_STACKTRACE_LENGTH = 16_384;
    static final int MAX_VALUE_LENGTH = 2_048;
    private static final int MAX_CAUSES = 8;
    private static final int MAX_ATTRIBUTES = 32;

    /** The SDK and its exporters report their own failures here; exporting those would feed the failure. */
    private static final String OPEN_TELEMETRY_LOGGERS = "io.opentelemetry.";

    private final OpenTelemetry openTelemetry;

    OtlpLogbackAppender(OpenTelemetry openTelemetry) {
        this.openTelemetry = openTelemetry;
        setName(NAME);
    }

    @Override
    protected void append(ILoggingEvent event) {
        String loggerName = event.getLoggerName();
        if (loggerName.startsWith(OPEN_TELEMETRY_LOGGERS)) {
            return;
        }
        Level level = event.getLevel();
        LogRecordBuilder record = openTelemetry.getLogsBridge()
                .get(loggerName)
                .logRecordBuilder()
                .setTimestamp(event.getInstant())
                .setContext(Context.current())
                .setSeverity(severity(level))
                .setSeverityText(level.levelStr)
                .setBody(clean(event.getFormattedMessage(), MAX_BODY_LENGTH));

        int attributes = 0;
        for (Map.Entry<String, String> entry : event.getMDCPropertyMap().entrySet()) {
            if (attributes++ < MAX_ATTRIBUTES) {
                setAttribute(record, entry.getKey(), entry.getValue());
            }
        }
        if (event.getKeyValuePairs() != null) {
            for (KeyValuePair pair : event.getKeyValuePairs()) {
                if (attributes++ < MAX_ATTRIBUTES) {
                    setAttribute(record, pair.key, pair.value);
                }
            }
        }

        // Set last, so that MDC entries with these names cannot replace them.
        record.setAttribute("logger.name", loggerName);
        record.setAttribute("thread.name", event.getThreadName());
        IThrowableProxy thrown = event.getThrowableProxy();
        if (thrown != null) {
            record.setAttribute("exception.type", thrown.getClassName());
            String message = clean(thrown.getMessage(), MAX_VALUE_LENGTH);
            if (message != null) {
                record.setAttribute("exception.message", message);
            }
            record.setAttribute("exception.stacktrace", stackTrace(thrown));
            String sqlState = sqlState(thrown);
            if (sqlState != null) {
                record.setAttribute("sql_state", sqlState);
            }
        }
        record.emit();
    }

    private static void setAttribute(LogRecordBuilder record, String name, Object value) {
        if (name == null || value == null) {
            return;
        }
        record.setAttribute(name, LogRedactor.isSensitiveName(name)
                ? LogRedactor.REDACTED
                : clean(String.valueOf(value), MAX_VALUE_LENGTH));
    }

    /** Redacts, then limits the length. */
    static String clean(String raw, int maxLength) {
        if (raw == null) {
            return null;
        }
        String text = raw;
        if (text.length() > 2 * maxLength) {
            // Cut at whitespace: half an address or token would no longer be recognized.
            int cut = 2 * maxLength;
            while (cut > 0 && !Character.isWhitespace(text.charAt(cut))) {
                cut--;
            }
            text = text.substring(0, cut) + " ...";
        }
        text = LogRedactor.redact(text);
        return text.length() <= maxLength ? text : text.substring(0, maxLength) + "...";
    }

    /** Built from the parts rather than from printed text, so that only messages need redaction. */
    private static String stackTrace(IThrowableProxy thrown) {
        StringBuilder text = new StringBuilder();
        IThrowableProxy current = thrown;
        for (int depth = 0; current != null && depth < MAX_CAUSES; depth++, current = current.getCause()) {
            appendThrowable(text, depth == 0 ? "" : "Caused by: ", current);
            IThrowableProxy[] suppressed = current.getSuppressed();
            for (int i = 0; suppressed != null && i < suppressed.length && i < MAX_CAUSES; i++) {
                appendThrowable(text, "Suppressed: ", suppressed[i]);
            }
        }
        return text.length() <= MAX_STACKTRACE_LENGTH ? text.toString() : text.substring(0, MAX_STACKTRACE_LENGTH) + "...";
    }

    private static void appendThrowable(StringBuilder text, String label, IThrowableProxy thrown) {
        if (text.length() > MAX_STACKTRACE_LENGTH) {
            return;
        }
        text.append(label).append(thrown.getClassName());
        String message = clean(thrown.getMessage(), MAX_VALUE_LENGTH);
        if (message != null) {
            text.append(": ").append(message);
        }
        text.append('\n');
        for (StackTraceElementProxy frame : thrown.getStackTraceElementProxyArray()) {
            if (text.length() > MAX_STACKTRACE_LENGTH) {
                return;
            }
            text.append('\t').append(frame.getSTEAsString()).append('\n');
        }
    }

    private static String sqlState(IThrowableProxy thrown) {
        if (!(thrown instanceof ThrowableProxy proxy)) {
            return null;
        }
        Throwable current = proxy.getThrowable();
        for (int depth = 0; current != null && depth < MAX_CAUSES; depth++, current = current.getCause()) {
            if (current instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    private static Severity severity(Level level) {
        return switch (level.toInt()) {
            case Level.ERROR_INT -> Severity.ERROR;
            case Level.WARN_INT -> Severity.WARN;
            case Level.INFO_INT -> Severity.INFO;
            case Level.DEBUG_INT -> Severity.DEBUG;
            default -> Severity.TRACE;
        };
    }
}
