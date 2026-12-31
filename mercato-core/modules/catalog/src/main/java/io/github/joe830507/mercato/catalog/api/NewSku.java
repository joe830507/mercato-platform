package io.github.joe830507.mercato.catalog.api;

import io.github.joe830507.mercato.libs.eventenvelope.Money;
import java.util.List;

/**
 * @param skuCode the seller's own code, unique per seller regardless of case
 * @param attributes what tells this SKU apart from its siblings, for example color and size
 * @param imageUrl optional
 * @param status {@code null} means {@link SkuStatus#ACTIVE}
 */
public record NewSku(
        String skuId,
        String skuCode,
        List<SkuAttribute> attributes,
        String imageUrl,
        SkuStatus status,
        Money price) {

    public NewSku {
        attributes = attributes == null ? List.of() : List.copyOf(attributes);
        status = status == null ? SkuStatus.ACTIVE : status;
    }
}
