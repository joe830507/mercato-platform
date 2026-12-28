package io.github.joe830507.mercato.cart.internal;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(CartProperties.class)
class CartConfiguration {
}
