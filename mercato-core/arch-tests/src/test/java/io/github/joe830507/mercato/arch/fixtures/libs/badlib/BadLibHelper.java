package io.github.joe830507.mercato.arch.fixtures.libs.badlib;

import io.github.joe830507.mercato.arch.fixtures.promotion.api.PromotionApi;

/**
 * Synthetic fixture representing a shared lib illegally depending on a future 8th domain module.
 */
public final class BadLibHelper {

    public Class<?> leakedModuleApi() {
        return PromotionApi.class;
    }
}
