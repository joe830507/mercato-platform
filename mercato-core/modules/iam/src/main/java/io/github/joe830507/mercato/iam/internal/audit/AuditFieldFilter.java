package io.github.joe830507.mercato.iam.internal.audit;

import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Decides which fields of an audit entry may be stored (section 6 of the IAM design).
 *
 * <p>Fields named like a credential are dropped at any depth and reported to the caller. The before and
 * after states also keep only allowlisted top-level fields.
 */
final class AuditFieldFilter {

    private static final Logger log = LoggerFactory.getLogger(AuditFieldFilter.class);

    private static final Set<String> STATE_FIELDS =
            Set.of("status", "roleCode", "scopeType", "scopeId", "permissionCodes", "version");
    private static final List<String> SENSITIVE_NAME_PARTS =
            List.of("password", "token", "secret", "cookie", "authorization");
    private static final TypeReference<LinkedHashMap<String, Object>> JSON_OBJECT = new TypeReference<>() {
    };

    private final ObjectMapper objectMapper;

    AuditFieldFilter(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    Map<String, Object> filterState(Map<String, Object> state, List<String> blockedFields) {
        Map<String, Object> filtered = filterMetadata(state, blockedFields);
        if (filtered != null) {
            filtered.keySet().removeIf(name -> {
                boolean unknown = !STATE_FIELDS.contains(name);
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
                filtered.put(name, filterValue(value, blockedFields));
            }
        });
        return filtered;
    }

    private static Object filterValue(Object value, List<String> blockedFields) {
        return switch (value) {
            case String text -> stripNul(text);
            case Map<?, ?> object -> filterObject(object, blockedFields);
            case List<?> array -> {
                List<Object> filtered = new ArrayList<>(array.size());
                array.forEach(item -> filtered.add(filterValue(item, blockedFields)));
                yield filtered;
            }
            case null, default -> value;
        };
    }

    private static boolean isSensitive(String name) {
        String lowerCase = name.toLowerCase(Locale.ROOT);
        return SENSITIVE_NAME_PARTS.stream().anyMatch(lowerCase::contains);
    }

    /** PostgreSQL cannot store NUL in text or JSONB. */
    static String stripNul(String raw) {
        return raw.replace("\u0000", "");
    }
}
