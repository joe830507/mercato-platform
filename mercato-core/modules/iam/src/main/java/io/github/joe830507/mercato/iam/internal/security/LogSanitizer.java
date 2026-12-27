package io.github.joe830507.mercato.iam.internal.security;

/**
 * Sanitizes untrusted strings before writing them to structured logs so CRLF / control characters
 * cannot forge log lines.
 */
public final class LogSanitizer {

    private LogSanitizer() {
    }

    public static String sanitize(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\t') {
                sb.append("\\t");
            } else if (!Character.isISOControl(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
