package io.github.joe830507.mercato.cart.internal;

import java.util.regex.Pattern;

/** The form of a SKU ID, in requests and in events. */
final class SkuIds {

    private static final Pattern FORM = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private SkuIds() {
    }

    static boolean isValid(String skuId) {
        return skuId != null && FORM.matcher(skuId).matches();
    }
}
