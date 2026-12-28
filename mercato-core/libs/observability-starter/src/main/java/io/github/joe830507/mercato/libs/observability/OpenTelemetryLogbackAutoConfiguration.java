package io.github.joe830507.mercato.libs.observability;

import io.opentelemetry.api.OpenTelemetry;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.opentelemetry.autoconfigure.OpenTelemetrySdkAutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Installs the Spring-managed {@link OpenTelemetry} SDK into {@link OtlpLogbackAppender}
 * so structured application logs (including {@code ERROR} alerts and MDC attributes such as
 * {@code correlation_id}) are exported over OTLP to Loki.
 */
@AutoConfiguration(after = OpenTelemetrySdkAutoConfiguration.class)
@ConditionalOnClass(OpenTelemetry.class)
@ConditionalOnBean(OpenTelemetry.class)
public class OpenTelemetryLogbackAutoConfiguration {

    @Bean
    InitializingBean openTelemetryLogbackAppenderInstaller(OpenTelemetry openTelemetry) {
        return () -> OtlpLogbackAppender.install(openTelemetry);
    }
}
