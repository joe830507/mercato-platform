package io.github.joe830507.mercato.cart.internal;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class CartLimitsTest {

    @Test
    void missingOrOutOfRangeValuesStopTheStartup() {
        new CartLimits(1, 1);
        new CartLimits(100, 999);
        for (Integer[] limits : new Integer[][] {{null, 99}, {50, null}, {0, 99}, {101, 99}, {50, 0}, {50, 1000}}) {
            assertThatThrownBy(() -> new CartLimits(limits[0], limits[1])).isInstanceOf(IllegalStateException.class);
        }
    }
}
