package io.github.joe830507.mercato.iam.internal.audit;

import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Decides which fields of an audit entry may be stored (section 6 of the IAM design).
 *
 * <p>Fields named like a credential are dropped at any depth, and tokens inside text values are redacted.
 * Both are reported to the caller by field name. The before and after states also keep only the top-level
 * fields allowlisted for the resource type.
 */
final class AuditFieldFilter {

    private static final Logger log = LoggerFactory.getLogger(AuditFieldFilter.class);

    private static final Set<String> IAM_STATE_FIELDS =
            Set.of("status", "roleCode", "scopeType", "scopeId", "permissionCodes", "version");
    /** Keep each resource's fields separate so that, for example, {@code name} stays out of IAM states. */
    private static final Map<String, Set<String>> RESOURCE_STATE_FIELDS = Map.of(
            "product", Set.of(
                    "status", "version", "sellerId", "categoryId", "title", "brand", "imageCount", "skuCount"),
            "sku", Set.of(
                    "status", "version", "skuCode", "specName", "priceMinor", "currency", "priceVersion", "imageUrl"),
            "category", Set.of("name", "parentId", "version"),
            "stock", Set.of("availableQty", "reservedQty"),
            "order", Set.of("status", "version", "carrier", "trackingNumber"),
            "refund", Set.of("status", "attemptCount", "settlementMethod", "externalReferenceNo"),
            "reconciliation_run", Set.of("status", "targetDate"),
            "reconciliation_discrepancy", Set.of("resolved"));
    /** Compared with names in lower case and without punctuation, so {@code card_number} matches too. */
    static final List<String> SENSITIVE_NAME_PARTS = List.of(
            "password", "token", "secret", "cookie", "authorization",
            "totp", "otpcode", "recoverycode", "cardnumber", "cvv", "cvc");
    private static final Pattern PUNCTUATION = Pattern.compile("[^\\p{L}\\p{N}]");
    private static final TypeReference<LinkedHashMap<String, Object>> JSON_OBJECT = new TypeReference<>() {
    };

    private final ObjectMapper objectMapper;

    AuditFieldFilter(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    Map<String, Object> filterState(String resourceType, Map<String, Object> state, List<String> blockedFields) {
        Set<String> allowed = RESOURCE_STATE_FIELDS.getOrDefault(resourceType, IAM_STATE_FIELDS);
        Map<String, Object> filtered = filterMetadata(state, blockedFields);
        if (filtered != null) {
            filtered.keySet().removeIf(name -> {
                boolean unknown = !allowed.contains(name);
                if (unknown) {
                    log.warn("Dropped audit state field that is not on the allowlist: {}", LogSanitizer.sanitize(name));
                }
                return unknown;
            });
        }
        return filtered;
    }

    Map<String, Object> filterMetadata(Map<String, Object> metadata, List<String> blockedFields) {
        if (metadata == null) {
            return null;
        }
        // Go through JSON first, so that fields inside sets, arrays and beans are checked as well.
        Map<String, Object> json = objectMapper.readValue(objectMapper.writeValueAsString(metadata), JSON_OBJECT);
        return filterObject(json, blockedFields);
    }

    private static Map<String, Object> filterObject(Map<?, ?> source, List<String> blockedFields) {
        Map<String, Object> filtered = new LinkedHashMap<>();
        source.forEach((rawName, value) -> {
            String name = stripNul(rawName.toString());
            if (isSensitive(name)) {
                blockedFields.add(name);
            } else {
                filtered.put(name, filterValue(name, value, blockedFields));
            }
        });
        return filtered;
    }

    private static Object filterValue(String name, Object value, List<String> blockedFields) {
        return switch (value) {
            case String text -> {
                AuditTextSanitizer.Result result = AuditTextSanitizer.redactTokens(stripNul(text));
                blockedFields.addAll(Collections.nCopies(result.redactions(), name));
                yield result.text();
            }
            case Map<?, ?> object -> filterObject(object, blockedFields);
            case List<?> array -> {
                List<Object> filtered = new ArrayList<>(array.size());
                array.forEach(item -> filtered.add(filterValue(name, item, blockedFields)));
                yield filtered;
            }
            case null, default -> value;
        };
    }

    private static boolean isSensitive(String name) {
        String normalized = PUNCTUATION.matcher(name).replaceAll("").toLowerCase(Locale.ROOT);
        return SENSITIVE_NAME_PARTS.stream().anyMatch(normalized::contains);
    }

    /** PostgreSQL cannot store NUL in text or JSONB. */
    private static String stripNul(String raw) {
        return raw.replace("\u0000", "");
    }
}
