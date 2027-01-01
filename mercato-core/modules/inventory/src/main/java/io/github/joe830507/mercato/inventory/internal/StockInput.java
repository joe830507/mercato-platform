package io.github.joe830507.mercato.inventory.internal;

import static io.github.joe830507.mercato.inventory.internal.StockProblem.invalid;

import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.CRC32C;
import tools.jackson.databind.JsonNode;

final class StockInput {

    static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private StockInput() {
    }

    static Set<String> skuIds(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw invalid("skuIds", "REQUIRED", "Provide at least one SKU");
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String id : raw.split(",", -1)) {
            if (!ID.matcher(id).matches()) {
                throw invalid("skuIds", "INVALID_FORMAT", "Invalid SKU ID");
            }
            if (ids.add(id) && ids.size() > 100) {
                throw invalid("skuIds", "TOO_LONG", "At most 100 distinct SKUs");
            }
        }
        return ids;
    }

    static int size(String value) {
        if (value == null) {
            return 20;
        }
        if (!value.matches("[0-9]+")) {
            throw invalid("size", "INVALID_FORMAT", "Expected an integer");
        }
        try {
            int size = Integer.parseInt(value);
            if (size >= 1 && size <= 100) {
                return size;
            }
        } catch (NumberFormatException ignored) {
            // Outside the integer range.
        }
        throw invalid("size", "INVALID_VALUE", "Expected 1 to 100");
    }

    static String cursor(String skuId, long id) {
        ByteBuffer bytes = ByteBuffer.allocate(Long.BYTES + Integer.BYTES).putLong(id);
        CRC32C checksum = new CRC32C();
        checksum.update(skuId.getBytes(StandardCharsets.UTF_8));
        checksum.update(bytes.array(), 0, Long.BYTES);
        bytes.putInt((int) checksum.getValue());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.array());
    }

    static Long position(String skuId, String cursor) {
        if (cursor == null) {
            return null;
        }
        if (cursor.matches("[A-Za-z0-9_-]{16}")) {
            long id = ByteBuffer.wrap(Base64.getUrlDecoder().decode(cursor)).getLong();
            if (id > 0 && cursor(skuId, id).equals(cursor)) {
                return id;
            }
        }
        throw invalid("cursor", "INVALID_FORMAT", "Invalid cursor for this SKU");
    }

    record Request(String key, int delta, String reason) {
    }

    static Request request(String key, JsonNode body) {
        if (key == null || key.isEmpty()) {
            throw invalid("Idempotency-Key", "REQUIRED", "Missing header");
        }
        if (!ID.matcher(key).matches()) {
            throw invalid("Idempotency-Key", "INVALID_FORMAT", "Invalid adjustment ID");
        }
        JsonNode delta = body.get("delta");
        if (delta == null || delta.isNull()) {
            throw invalid("delta", "REQUIRED", "Provide a delta");
        }
        if (!delta.isIntegralNumber()) {
            throw invalid("delta", "INVALID_FORMAT", "Expected a JSON integer");
        }
        if (!delta.canConvertToInt() || delta.intValue() == 0
                || Math.abs((long) delta.intValue()) > StockAdjustment.MAX_QUANTITY_DELTA) {
            throw invalid("delta", "INVALID_VALUE", "Expected a nonzero delta within ±100000");
        }
        JsonNode reason = body.get("reason");
        if (reason == null || reason.isNull()) {
            throw invalid("reason", "REQUIRED", "Provide a reason");
        }
        if (!reason.isString()) {
            throw invalid("reason", "INVALID_FORMAT", "Expected a string");
        }
        String text = reason.asString().strip();
        int length = text.codePointCount(0, text.length());
        if (length < StockAdjustment.MIN_REASON_LENGTH) {
            throw invalid("reason", "TOO_SHORT", "At least 5 characters required");
        }
        if (length > StockAdjustment.MAX_REASON_LENGTH) {
            throw invalid("reason", "TOO_LONG", "At most 500 characters allowed");
        }
        if (text.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE)) {
            throw invalid("reason", "INVALID_FORMAT", "Invalid character");
        }
        return new Request(key, delta.intValue(), text);
    }
}
