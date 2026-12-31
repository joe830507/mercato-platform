package io.github.joe830507.mercato.catalog.api;

import java.util.List;

/**
 * @param specName the attribute values joined with {@code " / "}; empty without attributes
 * @param priceVersion starts at 1 and increases by one each time the price really changes
 * @param skuCode the seller's own code; never shown to buyers
 * @param imageUrl {@code null} when the SKU has no image of its own
 */
public record SkuSnapshot(
        String skuId,
        String sellerId,
        String specName,
        SkuStatus status,
        long priceMinor,
        String currency,
        long priceVersion,
        String skuCode,
        List<SkuAttribute> attributes,
        String imageUrl) {

    private static final String LEGACY_ATTRIBUTE = "規格";

    /**
     * Rejects incomplete or overlong event data; the catalog itself never produces any. Events written
     * before SKUs had codes and attributes get the SKU ID as the code, and their name as one attribute.
     */
    public SkuSnapshot {
        EventText.require(skuId, EventText.MAX_ID, "skuId");
        EventText.require(sellerId, EventText.MAX_ID, "sellerId");
        EventText.require(specName, EventText.MAX_SPEC_NAME, "specName");
        EventText.require(currency, EventText.MAX_CURRENCY, "currency");
        EventText.requireOptional(imageUrl, EventText.MAX_URL, "imageUrl");
        if (status == null) {
            throw new IllegalArgumentException("status must not be null");
        }
        if (priceMinor <= 0 || priceVersion < 1) {
            throw new IllegalArgumentException("priceMinor and priceVersion must be positive");
        }
        skuCode = skuCode == null ? skuId : skuCode;
        EventText.require(skuCode, EventText.MAX_SKU_CODE, "skuCode");
        if (attributes == null) {
            attributes = specName.isEmpty() ? List.of() : List.of(new SkuAttribute(LEGACY_ATTRIBUTE, specName));
        }
        attributes = List.copyOf(attributes);
        for (SkuAttribute attribute : attributes) {
            EventText.require(attribute.name(), EventText.MAX_ATTRIBUTE_NAME, "attribute name");
            // A converted legacy name is as long as specName may be.
            EventText.require(attribute.value(), EventText.MAX_SPEC_NAME, "attribute value");
        }
    }
}
