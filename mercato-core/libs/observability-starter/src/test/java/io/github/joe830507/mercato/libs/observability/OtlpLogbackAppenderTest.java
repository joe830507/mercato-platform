package io.github.joe830507.mercato.libs.observability;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.LogRecordProcessor;
import io.opentelemetry.sdk.logs.ReadWriteLogRecord;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.event.KeyValuePair;

class OtlpLogbackAppenderTest {

    private OpenTelemetry activeOtel;

    @AfterEach
    void tearDown() {
        if (activeOtel != null) {
            OtlpLogbackAppender.uninstall(activeOtel);
        }
        OtlpLogbackAppender.install(null);
    }

    @Test
    void exportsStructuredLogWithMdcKeyValuePairsNanosecondTimestampAndException() {
        List<LogRecordData> captured = new CopyOnWriteArrayList<>();
        activeOtel = newCapturingSdk(captured);
        OtlpLogbackAppender.install(activeOtel);

        LoggerContext context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());

        OtlpLogbackAppender appender = new OtlpLogbackAppender();
        appender.setContext(context);
        appender.start();

        Logger logger = context.getLogger("io.github.joe830507.mercato.outbox.OutboxRelay");
        Instant expectedInstant = Instant.ofEpochSecond(1_798_458_775L, 123_456_789L);

        LoggingEvent event = new LoggingEvent(
                Logger.FQCN,
                logger,
                Level.ERROR,
                "Outbox event transitioned to FAILED",
                new IllegalStateException("downstream unavailable"),
                null
        );
        event.setInstant(expectedInstant);
        event.setThreadName("relay-worker-1");
        event.setMDCPropertyMap(Map.of(CorrelationId.MDC_KEY, "corr-unit-001"));
        event.addKeyValuePair(new KeyValuePair("event_id", "01960000-0000-7000-8000-000000000001"));
        event.addKeyValuePair(new KeyValuePair("partition_key", "chk-unit-001"));

        appender.doAppend(event);

        assertThat(captured).hasSize(1);
        LogRecordData record = captured.getFirst();
        assertThat(record.getSeverity()).isEqualTo(Severity.ERROR);
        assertThat(record.getSeverityText()).isEqualTo("ERROR");
        assertThat(record.getBodyValue().asString()).isEqualTo("Outbox event transitioned to FAILED");
        assertThat(record.getTimestampEpochNanos())
                .isEqualTo(expectedInstant.getEpochSecond() * 1_000_000_000L + expectedInstant.getNano());
        assertThat(record.getAttributes().get(AttributeKey.stringKey("logger.name")))
                .isEqualTo("io.github.joe830507.mercato.outbox.OutboxRelay");
        assertThat(record.getAttributes().get(AttributeKey.stringKey("thread.name")))
                .isEqualTo("relay-worker-1");
        assertThat(record.getAttributes().get(AttributeKey.stringKey(CorrelationId.MDC_KEY)))
                .isEqualTo("corr-unit-001");
        assertThat(record.getAttributes().get(AttributeKey.stringKey("event_id")))
                .isEqualTo("01960000-0000-7000-8000-000000000001");
        assertThat(record.getAttributes().get(AttributeKey.stringKey("partition_key")))
                .isEqualTo("chk-unit-001");
        assertThat(record.getAttributes().get(AttributeKey.stringKey("exception.type")))
                .isEqualTo(IllegalStateException.class.getName());
        assertThat(record.getAttributes().get(AttributeKey.stringKey("exception.message")))
                .isEqualTo("downstream unavailable");
    }

    @Test
    void ignoresAllOpenTelemetryInternalLoggers() {
        List<LogRecordData> captured = new CopyOnWriteArrayList<>();
        activeOtel = newCapturingSdk(captured);
        OtlpLogbackAppender.install(activeOtel);

        LoggerContext context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());

        OtlpLogbackAppender appender = new OtlpLogbackAppender();
        appender.setContext(context);
        appender.start();

        Logger sdkLogger = context.getLogger("io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor");
        Logger exporterLogger = context.getLogger("io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter");
        Logger appLogger = context.getLogger("io.github.joe830507.mercato.inventory.InventoryCommandConsumer");

        appender.doAppend(new LoggingEvent(Logger.FQCN, sdkLogger, Level.WARN, "sdk warning", null, null));
        appender.doAppend(new LoggingEvent(Logger.FQCN, exporterLogger, Level.ERROR, "exporter error", null, null));
        appender.doAppend(new LoggingEvent(Logger.FQCN, appLogger, Level.ERROR, "app error", null, null));

        assertThat(captured).hasSize(1);
        assertThat(captured.getFirst().getBodyValue().asString()).isEqualTo("app error");
    }

    @Test
    void installAndUninstallUseCompareAndSetSemanticsAndLifecycleCleanup() {
        OpenTelemetry sdkA = newCapturingSdk(new CopyOnWriteArrayList<>());
        OpenTelemetry sdkB = newCapturingSdk(new CopyOnWriteArrayList<>());

        OpenTelemetryLogbackAutoConfiguration config = new OpenTelemetryLogbackAutoConfiguration();
        var lifecycleA = config.openTelemetryLogbackAppenderLifecycle(sdkA);
        var lifecycleB = config.openTelemetryLogbackAppenderLifecycle(sdkB);

        lifecycleA.afterPropertiesSet();
        assertThat(OtlpLogbackAppender.installed()).isSameAs(sdkA);

        // Uninstalling a different instance must NOT clear the active SDK
        assertThat(OtlpLogbackAppender.uninstall(sdkB)).isFalse();
        assertThat(OtlpLogbackAppender.installed()).isSameAs(sdkA);

        // Context switch: lifecycleB installs sdkB, then shutting down lifecycleA must NOT clear sdkB
        lifecycleB.afterPropertiesSet();
        assertThat(OtlpLogbackAppender.installed()).isSameAs(sdkB);

        lifecycleA.destroy();
        assertThat(OtlpLogbackAppender.installed()).isSameAs(sdkB);

        // Shutting down the active context clears it cleanly
        lifecycleB.destroy();
        assertThat(OtlpLogbackAppender.installed()).isNull();
    }

    private static OpenTelemetry newCapturingSdk(List<LogRecordData> sink) {
        LogRecordProcessor capturingProcessor = new LogRecordProcessor() {
            @Override
            public void onEmit(Context context, ReadWriteLogRecord logRecord) {
                sink.add(logRecord.toLogRecordData());
            }
        };
        SdkLoggerProvider loggerProvider = SdkLoggerProvider.builder()
                .addLogRecordProcessor(capturingProcessor)
                .build();
        return OpenTelemetrySdk.builder()
                .setLoggerProvider(loggerProvider)
                .build();
    }
}
