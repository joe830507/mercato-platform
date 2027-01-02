package io.github.joe830507.mercato.ordering.internal;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

record CheckoutInput(String buyer, String key, List<Item> items, Recipient recipient) {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    record Item(String skuId, int quantity, long expectedPriceMinor) {}

    record Recipient(String name, String phone, String address) {
        @Override public String toString() { return "Recipient[redacted]"; }
    }

    @Override public String toString() { return "CheckoutInput[redacted]"; }

    static class Invalid extends RuntimeException {
        final String field;
        final String code;

        Invalid(String field, String code, String reason) {
            super(reason);
            this.field = field;
            this.code = code;
        }
    }

    static CheckoutInput parse(String buyer, String key, JsonNode body, CheckoutLimits limits) {
        if (key == null || !ID.matcher(key).matches()) {
            throw new Invalid("Idempotency-Key", key == null ? "REQUIRED" : "INVALID_FORMAT",
                    "Supply a key of 1 to 64 letters, digits, underscores or hyphens");
        }
        JsonNode items = required(body.path("items"), "items");
        if (!items.isArray() || items.isEmpty()) {
            throw new Invalid("items", "INVALID_VALUE", "Supply a nonempty array");
        }
        if (items.size() > limits.maxDistinctSkus()) {
            throw new Invalid("items", "LIMIT_EXCEEDED", "Too many items");
        }
        var sorted = new TreeMap<String, Item>();
        for (int index = 0; index < items.size(); index++) {
            JsonNode item = items.get(index);
            String path = "items[" + index + "].";
            String id = text(item, "skuId", path);
            if (!ID.matcher(id).matches()) {
                throw new Invalid(path + "skuId", "INVALID_FORMAT", "Invalid SKU identifier");
            }
            if (sorted.containsKey(id)) {
                throw new Invalid(path + "skuId", "DUPLICATE", "Each SKU may occur only once");
            }
            long qty = positive(item, "quantity", path);
            if (qty > limits.maxQtyPerSku()) {
                throw new Invalid(path + "quantity", "LIMIT_EXCEEDED", "Quantity exceeds the purchase limit");
            }
            sorted.put(id, new Item(id, (int) qty, positive(item, "expectedPriceMinor", path)));
        }
        JsonNode recipient = required(body.path("recipient"), "recipient");
        String name = clean(recipient, "name", 1, 50);
        String phone = text(recipient, "phone", "recipient.")
                .replace('＋', '+').replace('－', '-').replaceAll("(?U)[\\s-]", "");
        for (char digit = '０'; digit <= '９'; digit++) {
            phone = phone.replace(digit, (char) ('0' + digit - '０'));
        }
        phone = phone.replaceFirst("^\\+886", "0");
        if (!phone.matches("09[0-9]{8}")) {
            throw new Invalid("recipient.phone", "INVALID_FORMAT", "Supply a Taiwan mobile number");
        }
        return new CheckoutInput(buyer, key, List.copyOf(sorted.values()),
                new Recipient(name, phone, clean(recipient, "address", 5, 200)));
    }

    private static JsonNode required(JsonNode node, String field) {
        if (node.isMissingNode() || node.isNull()) {
            throw new Invalid(field, "REQUIRED", "Field is required");
        }
        return node;
    }

    private static long positive(JsonNode item, String key, String path) {
        JsonNode value = required(item.path(key), path + key);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) {
            throw new Invalid(path + key, "INVALID_VALUE", "Supply a positive 64-bit JSON integer");
        }
        return value.longValue();
    }

    private static String text(JsonNode obj, String key, String path) {
        JsonNode value = required(obj.path(key), path + key);
        if (!value.isString()) {
            throw new Invalid(path + key, "INVALID_FORMAT", "Supply a string");
        }
        return value.stringValue();
    }

    private static String clean(JsonNode recipient, String key, int min, int max) {
        String raw = text(recipient, key, "recipient.");
        String value = raw.strip();
        int length = value.codePointCount(0, value.length());
        if (raw.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE)
                || length < min || length > max) {
            throw new Invalid("recipient." + key, "INVALID_VALUE",
                    "Supply " + min + " to " + max + " characters without control characters");
        }
        return value;
    }

    String hash() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            append(digest, "v1");
            for (Item item : items) {
                append(digest, item.skuId());
                append(digest, Integer.toString(item.quantity()));
                append(digest, Long.toString(item.expectedPriceMinor()));
            }
            append(digest, recipient.name());
            append(digest, recipient.phone());
            append(digest, recipient.address());
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void append(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }
}
