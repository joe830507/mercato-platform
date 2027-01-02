package io.github.joe830507.mercato.payment.internal;

import io.github.joe830507.mercato.payment.internal.gateway.GuardedPaymentGateway;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(PaymentProperties.class)
public class PaymentConfiguration {

    @Bean
    static PaymentProviderStartupGuard paymentProviderStartupGuard() {
        return new PaymentProviderStartupGuard();
    }

    @Bean
    InitializingBean paymentPropertiesValidator(PaymentProperties properties) {
        return properties::validate;
    }

    @Bean
    static BeanPostProcessor guardedPaymentGatewayPostProcessor(ObjectProvider<MeterRegistry> meterRegistryProvider) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                if (bean instanceof PaymentGateway gateway && !(bean instanceof GuardedPaymentGateway)) {
                    return new GuardedPaymentGateway(gateway, meterRegistryProvider.getIfAvailable());
                }
                return bean;
            }
        };
    }
}
