package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogText;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Field rules. Every method returns the value as it is stored, or throws {@link IllegalArgumentException}.
 * Lengths are counted in code points, after trimming Unicode whitespace.
 */
final class Fields {

    static final int MAX_SKUS = 100;
    private static final int MAX_IMAGES = 10;
    private static final int MAX_ATTRIBUTES = 5;
    private static final int MAX_URL = 2048;
    private static final long MIN_PRICE = 100;
    private static final long MAX_PRICE = 10_000_000_000L;

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern SKU_CODE = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern HOST = Pattern.compile("([A-Za-z0-9-]{1,63}\\.)+[A-Za-z][A-Za-z0-9-]{0,62}");
    private static final Pattern URL_FORBIDDEN = Pattern.compile("[\\p{IsWhite_Space}\\p{Cc}\\p{Cs}\\\\]");

    private Fields() {
    }

    static boolean isId(String value) {
        return value != null && ID.matcher(value).matches();
    }

    static String id(String value, String field) {
        if (!isId(value)) {
            throw new IllegalArgumentException(field + " must match " + ID.pattern() + ", got: " + value);
        }
        return value;
    }

    static String text(String value, int min, int max, String field) {
        return checked(value, min, max, field, false);
    }

    /** An optional reason given by an administrator; {@code null} when none is given. May contain line breaks. */
    static String reason(String reason) {
        return reason == null ? null : checked(reason, 5, 500, "reason", true);
    }

    static String categoryName(String name) {
        return text(name, 1, 100, "name");
    }

    static String title(String title) {
        return text(title, 1, 200, "title");
    }

    /** May contain line breaks and tabs. */
    static String description(String description) {
        return checked(description, 0, 10_000, "description", true);
    }

    static String brand(String brand) {
        if (brand == null || CatalogText.trim(brand).isEmpty()) {
            return null;
        }
        return text(brand, 1, 100, "brand");
    }

    static List<ProductImage> images(List<ProductImage> images) {
        if (images == null) {
            return List.of();
        }
        if (images.size() > MAX_IMAGES) {
            throw new IllegalArgumentException("a product has at most " + MAX_IMAGES + " images");
        }
        if (!images.isEmpty() && images.stream().filter(ProductImage::primary).count() != 1) {
            throw new IllegalArgumentException("exactly one image must be primary");
        }
        return images.stream().map(image -> new ProductImage(imageUrl(image.url()), image.primary())).toList();
    }

    static NewSku sku(NewSku sku) {
        id(sku.skuId(), "skuId");
        return new NewSku(
                sku.skuId(), skuCode(sku.skuCode()), attributes(sku.attributes()),
                sku.imageUrl() == null ? null : imageUrl(sku.imageUrl()), sku.status(), price(sku.price()));
    }

    static String skuCode(String skuCode) {
        String trimmed = skuCode == null ? "" : CatalogText.trim(skuCode);
        if (!SKU_CODE.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("skuCode must match " + SKU_CODE.pattern() + ", got: " + skuCode);
        }
        return trimmed;
    }

    static List<SkuAttribute> attributes(List<SkuAttribute> attributes) {
        if (attributes == null) {
            return List.of();
        }
        if (attributes.size() > MAX_ATTRIBUTES) {
            throw new IllegalArgumentException("a SKU has at most " + MAX_ATTRIBUTES + " attributes");
        }
        List<SkuAttribute> checked = attributes.stream()
                .map(a -> new SkuAttribute(
                        text(a.name(), 1, 30, "attribute name"), text(a.value(), 1, 100, "attribute value")))
                .toList();
        Set<String> names = new HashSet<>();
        if (!checked.stream().allMatch(a -> names.add(CatalogText.normalize(a.name())))) {
            throw new IllegalArgumentException("attribute names of a SKU must differ");
        }
        return checked;
    }

    static String specName(List<SkuAttribute> attributes) {
        return String.join(" / ", attributes.stream().map(SkuAttribute::value).toList());
    }

    static Money price(Money price) {
        if (price == null || !"TWD".equals(price.currency()) || price.amountMinor() < MIN_PRICE
                || price.amountMinor() > MAX_PRICE || price.amountMinor() % 100 != 0) {
            throw new IllegalArgumentException(
                    "price must be a whole-dollar TWD amount from 1 to 100,000,000 dollars, got: " + price);
        }
        return price;
    }

    /** Looks at the text only: nothing is resolved or requested. A non-ASCII host is stored as punycode. */
    static String imageUrl(String url) {
        if (url == null || URL_FORBIDDEN.matcher(url).find()) {
            throw invalidUrl(url);
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException ex) {
            throw invalidUrl(url);
        }
        String authority = uri.getRawAuthority();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || authority == null || authority.contains("@")) {
            throw invalidUrl(url);
        }
        int colon = authority.lastIndexOf(':');
        String host = colon < 0 ? authority : authority.substring(0, colon);
        String port = colon < 0 ? "" : authority.substring(colon + 1);
        if (!port.isEmpty() && !port.equals("443")) {
            throw invalidUrl(url);
        }
        String ascii;
        try {
            ascii = host.chars().allMatch(c -> c < 128) ? host : IDN.toASCII(host);
        } catch (IllegalArgumentException ex) {
            throw invalidUrl(url);
        }
        String lower = ascii.toLowerCase(Locale.ROOT);
        if (!HOST.matcher(ascii).matches() || lower.endsWith(".localhost")
                || lower.endsWith(".local") || lower.endsWith(".internal")) {
            throw invalidUrl(url);
        }
        String stored = ascii.equals(host) ? url : url.replaceFirst(Pattern.quote(host), ascii);
        if (stored.codePointCount(0, stored.length()) > MAX_URL) {
            throw invalidUrl(url);
        }
        return stored;
    }

    private static String checked(String value, int min, int max, String field, boolean multiline) {
        if (value == null) {
            throw new IllegalArgumentException(field + " must not be null");
        }
        String trimmed = CatalogText.trim(value);
        int length = trimmed.codePointCount(0, trimmed.length());
        if (length < min || length > max) {
            throw new IllegalArgumentException(field + " must have " + min + " to " + max + " characters");
        }
        // Unpaired surrogates cannot be stored either.
        if (trimmed.codePoints().anyMatch(c -> Character.getType(c) == Character.SURROGATE
                || Character.isISOControl(c) && !(multiline && (c == '\n' || c == '\r' || c == '\t')))) {
            throw new IllegalArgumentException(field + " must not contain control characters");
        }
        return trimmed;
    }

    private static IllegalArgumentException invalidUrl(String url) {
        return new IllegalArgumentException("not an acceptable https image URL: " + url);
    }
}
