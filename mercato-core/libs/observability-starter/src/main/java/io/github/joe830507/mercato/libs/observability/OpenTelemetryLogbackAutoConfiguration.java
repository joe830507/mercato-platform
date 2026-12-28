package io.github.joe830507.mercato.libs.observability;

import io.opentelemetry.api.OpenTelemetry;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Installs the Spring-managed {@link OpenTelemetry} SDK into {@link OtlpLogbackAppender} on
 * startup and uninstalls it cleanly on {@code ApplicationContext} shutdown so structured
 * application logs (including {@code ERROR} alerts and MDC attributes such as
 * {@code correlation_id}) are exported over OTLP to Loki without leaking stale SDK references
 * across context restarts.
 */
@AutoConfiguration(after = OpenTelemetrySdkAutoConfiguration.class)
@ConditionalOnClass(OpenTelemetry.class)
@ConditionalOnBean(OpenTelemetry.class)
public class OpenTelemetryLogbackAutoConfiguration {

    @Bean
    OtlpLogbackAppenderLifecycle openTelemetryLogbackAppenderLifecycle(OpenTelemetry openTelemetry) {
        return new OtlpLogbackAppenderLifecycle(openTelemetry);
    }

    static final class OtlpLogbackAppenderLifecycle implements InitializingBean, DisposableBean {

        private final OpenTelemetry openTelemetry;

        OtlpLogbackAppenderLifecycle(OpenTelemetry openTelemetry) {
            this.openTelemetry = openTelemetry;
        }

        @Override
        public void afterPropertiesSet() {
            OtlpLogbackAppender.install(openTelemetry);
        }

        @Override
        public void destroy() {
            OtlpLogbackAppender.uninstall(openTelemetry);
        }
    }
}
