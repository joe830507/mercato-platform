package io.github.joe830507.mercato.libs.observability;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes credentials, e-mail addresses and database row values from text before it leaves the process
 * in exported logs. Runs on the logging thread, so every pattern is written to avoid backtracking over
 * long input.
 *
 * <p>Pattern matching cannot recognize every secret: a value with no telling key, scheme or shape
 * passes through. Code must still not log secrets.
 */
final class LogRedactor {

    static final String REDACTED = "[REDACTED]";

    /** PostgreSQL detail and batch dumps hold row values that may span lines, so the rest of the text goes. */
    private static final Pattern DATABASE_DUMP = Pattern.compile(
            "(?s)(\\b(?:Detail|DETAIL):|\\bFailing row contains\\b|\\bBatch entry \\d++ ).*+");

    private static final Pattern KEY_VALUES = Pattern.compile("\\bKey \\([^\\r\\n]*+");
    private static final Pattern SQL_PARAMETERS = Pattern.compile("(?i)\\b(Parameters:)[^\\r\\n]*+");

    /** A name, the quote that may close it (escaped or not), then {@code =}, {@code :} or {@code =>}. */
    private static final Pattern NAME_AND_SEPARATOR = Pattern.compile(
            "(?<![\\w.-])([\\w.-]++)(?:\\\\*+[\"'])?+\\]?+[ \\t]*+(?:=>|[:=])[ \\t]*+");

    private static final Pattern SENSITIVE_NAME = Pattern.compile(
            "(?i)passw(?:or)?d|passwd|pwd|secret|token|api[_.-]?key|private[_.-]?key|authorization|cookie"
                    + "|credential|session[_.-]?id");

    private static final Pattern AUTH_SCHEME = Pattern.compile("(?i)(?:Bearer|Basic|Digest|Token)[ \\t]++");

    private static final Pattern BEARER = Pattern.compile("(?i)\\b(Bearer)[ \\t]++[A-Za-z0-9._~+/=-]{8,}+");
    /** Base64 of {@code user:password}; the lookahead leaves words such as "Basic configuration" alone. */
    private static final Pattern BASIC = Pattern.compile(
            "\\b((?i:Basic))[ \\t]++(?=[A-Za-z0-9+/]*?(?:[0-9+/=]|[a-z][A-Z]))[A-Za-z0-9+/]{8,}+={0,2}+");
    private static final Pattern JWT = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]++\\.[A-Za-z0-9_-]++\\.[A-Za-z0-9_-]*+");
    private static final Pattern URL_PASSWORD = Pattern.compile("(://[^/\\s:@]*+:)[^/\\s@]++@");
    private static final Pattern EMAIL = Pattern.compile(
            "(?<![\\p{L}\\p{N}._%+-])(?:[\\p{L}\\p{N}._+-]|%(?!40))++(?:@|%40)"
                    + "[\\p{L}\\p{N}-]++(?:\\.[\\p{L}\\p{N}-]++)++");

    private LogRedactor() {
    }

    static boolean isSensitiveName(String name) {
        return SENSITIVE_NAME.matcher(name).find();
    }

    static String redact(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String text = redactDatabaseDump(raw);
        text = KEY_VALUES.matcher(text).replaceAll("Key " + REDACTED);
        text = SQL_PARAMETERS.matcher(text).replaceAll("$1 " + REDACTED);
        text = redactNamedValues(text);
        text = BEARER.matcher(text).replaceAll("$1 " + REDACTED);
        text = BASIC.matcher(text).replaceAll("$1 " + REDACTED);
        text = JWT.matcher(text).replaceAll(REDACTED);
        text = URL_PASSWORD.matcher(text).replaceAll("$1" + REDACTED + "@");
        return EMAIL.matcher(text).replaceAll("[REDACTED_EMAIL]");
    }

    private static String redactDatabaseDump(String text) {
        Matcher matcher = DATABASE_DUMP.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        String marker = matcher.group(1);
        String dump = matcher.group().substring(marker.length()).stripLeading();
        if (marker.endsWith(":") && dump.startsWith("Failing row contains")) {
            marker = marker + " Failing row contains";
        }
        return text.substring(0, matcher.start()) + marker.stripTrailing() + " " + REDACTED;
    }

    /** Replaces the value of every sensitive name, in one pass so that no value is redacted twice. */
    private static String redactNamedValues(String text) {
        Matcher matcher = NAME_AND_SEPARATOR.matcher(text);
        StringBuilder result = null;
        int copied = 0;
        int from = 0;
        while (from < text.length() && matcher.find(from)) {
            from = matcher.end();
            String name = matcher.group(1);
            if (!isSensitiveName(name)) {
                continue;
            }
            int start = from;
            int end;
            int quote = start;
            while (quote < text.length() && text.charAt(quote) == '\\') {
                quote++;
            }
            if (quote < text.length() && (text.charAt(quote) == '"' || text.charAt(quote) == '\'')) {
                int escapes = quote - start;
                start = quote + 1;
                end = closingQuote(text, start, text.charAt(quote), escapes);
            } else {
                end = unquotedEnd(text, start, name);
            }
            if (end <= start) {
                continue;
            }
            if (result == null) {
                result = new StringBuilder(text.length());
            }
            result.append(text, copied, start).append(REDACTED);
            copied = end;
            from = end;
        }
        return result == null ? text : result.append(text, copied, text.length()).toString();
    }

    /**
     * Index where the quoted value ends. A quote escaped {@code escapes} times closes it; more
     * backslashes make it part of the value. Without a closing quote the value runs to the line end.
     */
    private static int closingQuote(String text, int start, char quote, int escapes) {
        int backslashes = 0;
        for (int i = start; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == quote && backslashes % (2 * escapes + 2) == escapes) {
                return i - escapes;
            }
            if (current == '\r' || current == '\n') {
                return i;
            }
            backslashes = current == '\\' ? backslashes + 1 : 0;
        }
        return text.length();
    }

    private static int unquotedEnd(String text, int start, String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        // Cookies and authorization headers hold several parts, as do lists and objects.
        if (lower.contains("cookie") || lower.contains("authorization")
                || (start < text.length() && (text.charAt(start) == '[' || text.charAt(start) == '{'))) {
            int end = start;
            while (end < text.length() && text.charAt(end) != '\r' && text.charAt(end) != '\n') {
                end++;
            }
            return end;
        }
        Matcher scheme = AUTH_SCHEME.matcher(text).region(start, text.length());
        int end = scheme.lookingAt() ? scheme.end() : start;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end)) && text.charAt(end) != '&') {
            end++;
        }
        // Punctuation that closes the surrounding list or sentence stays.
        while (end > start && ",;)}]\"'".indexOf(text.charAt(end - 1)) >= 0) {
            end--;
        }
        return end;
    }
}
