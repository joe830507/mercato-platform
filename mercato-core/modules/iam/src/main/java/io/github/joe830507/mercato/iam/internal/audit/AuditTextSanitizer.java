package io.github.joe830507.mercato.iam.internal.audit;

import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Cleans free text before it is stored forever in the audit log, or written to the application log.
 * Recognizable credentials are replaced by {@value #REDACTED}. A password written in ordinary prose
 * cannot be recognized (section 6 of the IAM design).
 */
public final class AuditTextSanitizer {

    static final String REDACTED = "[REDACTED]";

    private static final Pattern CONTROL_CHARACTER = Pattern.compile("\\p{Cc}");
    private static final Pattern LINE_BREAK_OR_TAB = Pattern.compile("\\R|\\t");

    // Repeated groups are possessive (*+): otherwise Java recurses once per repetition and overflows the stack.

    /** Characters that end a credential. ASCII punctuation is left out, because passwords contain it. */
    private static final String VALUE_END = "\\s，。；、！？）」』";
    private static final String END = "(?![^" + VALUE_END + "])";
    private static final String WORD = "[^" + VALUE_END + "]+";
    private static final String VALUE =
            "(?:\"[^\"]*\"|'[^']*'|\\d+(?:[ -]\\d+)*+" + END + "|(?:Bearer\\s+|Basic\\s+)?" + WORD + ")";
    private static final String NOT_REDACTED_YET = "(?!(?:(?:Bearer|Basic)\\s+)?\\[REDACTED\\]" + END + ")";

    /** The last parts may be missing or cut off, even inside the first one, as in a truncated path. */
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{5,}+(?:(?:\\.[A-Za-z0-9_-]*+){1,4}|\\z)");
    private static final Pattern BEARER = authorizationScheme("Bearer");
    private static final Pattern BEARER_OR_BASIC = authorizationScheme("Bearer|Basic");
    private static final Pattern NAMED_LIST = namedValue(
            Stream.of("cookie", "recoverycode"), VALUE + "(?:(?<=[,;])\\s+" + VALUE + ")*+");
    private static final Pattern NAMED_VALUE = namedValue(AuditFieldFilter.SENSITIVE_NAME_PARTS.stream(), VALUE);
    private static final Pattern DIGIT_GROUPS = Pattern.compile("\\d+(?:[ -]\\d+)*+");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final int MIN_CARD_LENGTH = 13;
    private static final int MAX_CARD_LENGTH = 19;

    private String text;
    private int redactions;

    private AuditTextSanitizer(String text) {
        this.text = text;
    }

    /**
     * @param redactions how many credentials were replaced
     */
    public record Result(String text, int redactions) {
    }

    /**
     * Puts the reason on one line, removes control characters and redacts credentials. Does not limit the
     * length: the caller has to do that afterwards, or a cut-off credential would not be recognized.
     */
    public static Result sanitizeReason(String reason) {
        if (reason == null) {
            return new Result(null, 0);
        }
        AuditTextSanitizer sanitizer = new AuditTextSanitizer(
                stripControlCharacters(LINE_BREAK_OR_TAB.matcher(reason).replaceAll(" ")));
        sanitizer.redact(JWT, "");
        sanitizer.redactCardNumbers();
        sanitizer.redact(NAMED_LIST, "$1");
        sanitizer.redact(NAMED_VALUE, "$1");
        sanitizer.redact(BEARER_OR_BASIC, "$1");
        return new Result(sanitizer.text, sanitizer.redactions);
    }

    /** For metadata text and resource ids: only tokens, because other values may be plain identifiers. */
    static Result redactTokens(String value) {
        AuditTextSanitizer sanitizer = new AuditTextSanitizer(value);
        sanitizer.redact(JWT, "");
        sanitizer.redact(BEARER, "$1");
        return new Result(sanitizer.text, sanitizer.redactions);
    }

    static String stripControlCharacters(String raw) {
        return CONTROL_CHARACTER.matcher(raw).replaceAll("");
    }

    private void redact(Pattern pattern, String keptPrefix) {
        text = pattern.matcher(text).replaceAll(match -> {
            redactions++;
            return keptPrefix + Matcher.quoteReplacement(REDACTED);
        });
    }

    /** A card number may stand between other numbers, so every run of whole digit groups is tried. */
    private void redactCardNumbers() {
        text = DIGIT_GROUPS.matcher(text).replaceAll(match -> Matcher.quoteReplacement(redactCards(match.group())));
    }

    private String redactCards(String digitGroups) {
        List<MatchResult> groups = DIGITS.matcher(digitGroups).results().toList();
        StringBuilder result = new StringBuilder();
        int copiedTo = 0;
        for (int first = 0; first < groups.size(); first++) {
            int last = lastGroupOfCard(groups, first);
            if (last >= 0) {
                result.append(digitGroups, copiedTo, groups.get(first).start()).append(REDACTED);
                copiedTo = groups.get(last).end();
                redactions++;
                first = last;
            }
        }
        return result.append(digitGroups, copiedTo, digitGroups.length()).toString();
    }

    /** Returns the last group of the longest card number that starts at {@code first}, or -1. */
    private static int lastGroupOfCard(List<MatchResult> groups, int first) {
        StringBuilder digits = new StringBuilder();
        int found = -1;
        for (int last = first; last < groups.size(); last++) {
            digits.append(groups.get(last).group());
            if (digits.length() > MAX_CARD_LENGTH) {
                break;
            }
            if (digits.length() >= MIN_CARD_LENGTH && passesLuhn(digits)) {
                found = last;
            }
        }
        return found;
    }

    private static boolean passesLuhn(CharSequence digits) {
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            int digit = digits.charAt(digits.length() - 1 - i) - '0';
            int weighted = i % 2 == 0 ? digit : digit * 2;
            sum += weighted > 9 ? weighted - 9 : weighted;
        }
        return sum % 10 == 0;
    }

    /** The credential may follow an encoded space, as in a URL. */
    private static Pattern authorizationScheme(String schemes) {
        return Pattern.compile(
                "(\\b(?:" + schemes + ")(?:\\s|%20|\\+)++)" + NOT_REDACTED_YET + WORD, Pattern.CASE_INSENSITIVE);
    }

    /** Matches {@code name=value} and {@code name: value}, with separators inside the name as in {@code card-number}. */
    private static Pattern namedValue(Stream<String> nameParts, String value) {
        String names = nameParts
                .map(name -> String.join("[ _.-]?", name.split("")))
                .collect(Collectors.joining("|"));
        return Pattern.compile(
                "((?:" + names + ")[\\w.-]*+[\"']?\\s*[=＝:：]\\s*)" + NOT_REDACTED_YET + value,
                Pattern.CASE_INSENSITIVE);
    }
}
