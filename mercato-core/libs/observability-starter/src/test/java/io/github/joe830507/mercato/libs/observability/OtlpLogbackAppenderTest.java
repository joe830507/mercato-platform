package io.github.joe830507.mercato.libs.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.read.ListAppender;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class OtlpLogbackAppenderTest {

    private final LoggerContext loggerContext = new LoggerContext();
    private final List<LogRecordData> exported = new CopyOnWriteArrayList<>();

    @AfterEach
    void stopLogback() {
        loggerContext.stop();
    }

    @Test
    void exportsSeverityLoggerContextFieldsExceptionAndCurrentTrace() {
        try (OpenTelemetrySdk sdk = sdk(SimpleLogRecordProcessor.create(collectingExporter()));
                SdkTracerProvider tracers = SdkTracerProvider.builder().build()) {
            Logger log = loggerWith(sdk);
            loggerContext.getMDCAdapter().put(CorrelationId.MDC_KEY, "corr-1");
            Span span = tracers.get("test").spanBuilder("work").startSpan();

            try (Scope ignored = span.makeCurrent()) {
                log.atError()
                        .addKeyValue("event_id", "0196")
                        .setCause(new IllegalStateException("outer", new SQLException("duplicate", "23505")))
                        .log("delivery failed");
            }
            span.end();
            log.warn("warned");
            log.info("informed");

            assertThat(exported).extracting(LogRecordData::getSeverity)
                    .containsExactly(Severity.ERROR, Severity.WARN, Severity.INFO);
            LogRecordData error = exported.getFirst();
            assertThat(error.getSeverityText()).isEqualTo("ERROR");
            assertThat(error.getBodyValue().asString()).isEqualTo("delivery failed");
            assertThat(error.getSpanContext().getTraceId()).isEqualTo(span.getSpanContext().getTraceId());
            assertThat(attribute(error, "logger.name")).isEqualTo("app.Relay");
            assertThat(attribute(error, CorrelationId.MDC_KEY)).isEqualTo("corr-1");
            assertThat(attribute(error, "event_id")).isEqualTo("0196");
            assertThat(attribute(error, "exception.type")).isEqualTo(IllegalStateException.class.getName());
            assertThat(attribute(error, "exception.message")).isEqualTo("outer");
            assertThat(attribute(error, "exception.stacktrace"))
                    .contains("java.lang.IllegalStateException: outer")
                    .contains("Caused by: java.sql.SQLException: duplicate")
                    .contains("\tat " + getClass().getName());
            assertThat(attribute(error, "sql_state")).isEqualTo("23505");
        }
    }

    @Test
    void redactsEveryExportedTextAndLimitsItsSize() {
        try (OpenTelemetrySdk sdk = sdk(SimpleLogRecordProcessor.create(collectingExporter()))) {
            Logger log = loggerWith(sdk);
            loggerContext.getMDCAdapter().put("access_token", "s3cr3t");
            loggerContext.getMDCAdapter().put("who", "alice@example.com");

            log.atError()
                    .addKeyValue("password", "s3cr3t")
                    .addKeyValue("header", "Authorization: Bearer s3cr3tTokenValue")
                    .setCause(new IllegalStateException("password=s3cr3t",
                            new SQLException("Detail: Failing row contains (bob@example.com, s3cr3t).")))
                    .log("login by alice@example.com token=s3cr3t " + "x ".repeat(100_000));

            LogRecordData record = exported.getFirst();
            assertThat(record.getBodyValue().asString() + record.getAttributes())
                    .doesNotContain("s3cr3t")
                    .doesNotContain("@example.com");
            assertThat(record.getBodyValue().asString().length())
                    .isLessThanOrEqualTo(OtlpLogbackAppender.MAX_BODY_LENGTH + 3);
        }
    }

    @Test
    void doesNothingWithoutAnSdk() {
        ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> console = new ListAppender<>();
        console.setContext(loggerContext);
        console.start();
        Logger log = loggerWith(OpenTelemetry.noop());
        log.addAppender(console);

        log.error("still logged", new IllegalStateException("x"));

        assertThat(console.list).hasSize(1);
        assertThat(loggerContext.getStatusManager().getCopyOfStatusList()).isEmpty();
    }

    @Test
    void anExporterThatNeverAnswersDoesNotHoldUpTheCaller() {
        AtomicInteger received = new AtomicInteger();
        CompletableResultCode never = new CompletableResultCode();
        LogRecordExporter stuck = exporter(records -> {
            received.addAndGet(records.size());
            return never;
        });
        BatchLogRecordProcessor processor = BatchLogRecordProcessor.builder(stuck)
                .setMaxQueueSize(64)
                .setMaxExportBatchSize(16)
                .setScheduleDelay(Duration.ofMillis(10))
                .build();
        OpenTelemetrySdk sdk = sdk(processor);
        Logger log = loggerWith(sdk);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                for (int i = 0; i < 20_000; i++) {
                    log.error("request {}", i);
                }
            });
            // Far fewer than were logged left the queue: the rest was dropped, not kept.
            assertThat(received.get()).isLessThanOrEqualTo(16);
        } finally {
            never.succeed();
            sdk.close();
        }
    }

    @Test
    void failuresOfTheExporterAreNotExportedAgain() {
        try (OpenTelemetrySdk sdk = sdk(SimpleLogRecordProcessor.create(collectingExporter()))) {
            Logger exporterLogger = loggerContext.getLogger("io.opentelemetry.exporter.internal.http.HttpExporter");
            exporterLogger.addAppender(loggerWith(sdk).getAppender(OtlpLogbackAppender.NAME));

            exporterLogger.error("Failed to export logs");

            assertThat(exported).isEmpty();
        }
    }

    @Test
    void anUnreachableEndpointLeavesLoggingWorking() {
        LogRecordExporter unreachable = OtlpHttpLogRecordExporter.builder()
                .setEndpoint("http://127.0.0.1:1/v1/logs")
                .build();
        try (OpenTelemetrySdk sdk = sdk(BatchLogRecordProcessor.builder(unreachable).build())) {
            Logger log = loggerWith(sdk);

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> log.error("nobody listens"));
        }
    }

    @Test
    void theAutoConfigurationAttachesOneAppenderToTheRootLogger() {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        try (OpenTelemetrySdk sdk = sdk(SimpleLogRecordProcessor.create(collectingExporter()))) {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(OpenTelemetryLogbackAutoConfiguration.class))
                    .withBean(OpenTelemetry.class, () -> sdk, definition -> definition.setDestroyMethodName(""))
                    .run(context -> {
                        LoggerFactory.getLogger("app.Wired").warn("through the root logger");
                        assertThat(root.getAppender(OtlpLogbackAppender.NAME)).isNotNull();
                    });
            root.detachAppender(OtlpLogbackAppender.NAME);

            assertThat(exported).extracting(record -> record.getBodyValue().asString())
                    .contains("through the root logger");
        }
    }

    private Logger loggerWith(OpenTelemetry openTelemetry) {
        loggerContext.setMDCAdapter(new LogbackMDCAdapter());
        OtlpLogbackAppender appender = new OtlpLogbackAppender(openTelemetry);
        appender.setContext(loggerContext);
        appender.start();
        Logger logger = loggerContext.getLogger("app.Relay");
        logger.addAppender(appender);
        return logger;
    }

    private static OpenTelemetrySdk sdk(io.opentelemetry.sdk.logs.LogRecordProcessor processor) {
        return OpenTelemetrySdk.builder()
                .setLoggerProvider(SdkLoggerProvider.builder().addLogRecordProcessor(processor).build())
                .build();
    }

    private LogRecordExporter collectingExporter() {
        return exporter(records -> {
            exported.addAll(records);
            return CompletableResultCode.ofSuccess();
        });
    }

    private static LogRecordExporter exporter(
            java.util.function.Function<Collection<LogRecordData>, CompletableResultCode> export) {
        return new LogRecordExporter() {
            @Override
            public CompletableResultCode export(Collection<LogRecordData> records) {
                return export.apply(records);
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        };
    }

    private static String attribute(LogRecordData record, String name) {
        return record.getAttributes().get(AttributeKey.stringKey(name));
    }
}
