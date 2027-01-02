package io.github.joe830507.mercato.ordering.internal;

import java.sql.SQLException;

/** Only fixed labels, class names and validated SQL states may reach the log. */
final class OrderFailureLog {
    private OrderFailureLog() {}

    static String describe(Throwable failure) {
        String state = "UNKNOWN";
        Throwable root = failure;
        for (Throwable current = failure; current != null; current = current.getCause()) {
            root = current;
            if (state.equals("UNKNOWN") && current instanceof SQLException sql
                    && sql.getSQLState() != null && sql.getSQLState().matches("[0-9A-Z]{5}")) {
                state = sql.getSQLState();
            }
            if (current.getCause() == current) {
                break;
            }
        }
        String reason = switch (state) {
            case "55P03" -> "LOCK_TIMEOUT";
            case "57014" -> "QUERY_TIMEOUT";
            default -> state.startsWith("08") ? "CONNECTION_FAILURE" : "DATABASE_FAILURE";
        };
        return "reason=" + reason + " cause=" + root.getClass().getSimpleName() + " sql_state=" + state;
    }
}
