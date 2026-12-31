package io.github.joe830507.mercato.libs.observability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.opentelemetry.api.OpenTelemetry;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Adds an appender to Logback's root logger that exports log events through the application's
 * {@link OpenTelemetry} SDK. It is added in code rather than in {@code logback-spring.xml} so that Spring
 * Boot's own logging configuration, and with it the console output, stays as it is.
 *
 * <p>Events logged before this bean exists only reach the console. The appender is deliberately not removed
 * when the context closes, so that what other beans log while being destroyed is exported too: closing the
 * SDK sends the queued records, and after that the SDK ignores new ones.
 */
@AutoConfiguration(after = OpenTelemetrySdkAutoConfiguration.class)
@ConditionalOnClass({OpenTelemetry.class, LoggerContext.class})
@ConditionalOnBean(OpenTelemetry.class)
public class OpenTelemetryLogbackAutoConfiguration {

    @Bean
    LogExport openTelemetryLogExport(OpenTelemetry openTelemetry) {
        return new LogExport(openTelemetry);
    }

    static final class LogExport implements InitializingBean {

        private final OpenTelemetry openTelemetry;

        LogExport(OpenTelemetry openTelemetry) {
            this.openTelemetry = openTelemetry;
        }

        @Override
        public void afterPropertiesSet() {
            if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
                OtlpLogbackAppender appender = new OtlpLogbackAppender(openTelemetry);
                appender.setContext(context);
                appender.start();
                Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
                // Only one at a time, also when a process starts a second application context.
                root.detachAppender(OtlpLogbackAppender.NAME);
                root.addAppender(appender);
            }
        }
    }
}
