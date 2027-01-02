package io.github.joe830507.mercato.payment.internal.mockpsp;

import java.util.Map;

/**
 * Deterministic Mock PSP behaviors mapped in-memory from {@code tok_mock_*} test tokens (docs/design/payment.md §10.4).
 * Raw tokens are never persisted or logged.
 */
enum MockPspTokenBehavior {
    SUCCESS,
    DECLINED,
    INSUFFICIENT_FUNDS,
    TIMEOUT_CHARGED,
    TIMEOUT_NOT_CHARGED,
    PROCESSING_SUCCESS,
    PROCESSING_DECLINED,
    WEBHOOK_DELAYED,
    WEBHOOK_DUPLICATE,
    WEBHOOK_OUT_OF_ORDER,
    WEBHOOK_AMOUNT_MISMATCH,
    REFUND_FAIL_TWICE,
    REFUND_FAIL_ALWAYS,
    REFUND_TIMEOUT_REFUNDED,
    REFUND_PROCESSING,
    RECON_MISSING_LOCAL,
    RECON_MISSING_PSP,
    RECON_AMOUNT_MISMATCH,
    RECON_STATUS_MISMATCH,
    UNRECOGNIZED;

    private static final Map<String, MockPspTokenBehavior> BY_TOKEN = Map.ofEntries(
            Map.entry("tok_mock_success", SUCCESS),
            Map.entry("tok_mock_declined", DECLINED),
            Map.entry("tok_mock_insufficient_funds", INSUFFICIENT_FUNDS),
            Map.entry("tok_mock_timeout_charged", TIMEOUT_CHARGED),
            Map.entry("tok_mock_timeout_not_charged", TIMEOUT_NOT_CHARGED),
            Map.entry("tok_mock_processing_success", PROCESSING_SUCCESS),
            Map.entry("tok_mock_processing_declined", PROCESSING_DECLINED),
            Map.entry("tok_mock_webhook_delayed", WEBHOOK_DELAYED),
            Map.entry("tok_mock_webhook_duplicate", WEBHOOK_DUPLICATE),
            Map.entry("tok_mock_webhook_out_of_order", WEBHOOK_OUT_OF_ORDER),
            Map.entry("tok_mock_webhook_amount_mismatch", WEBHOOK_AMOUNT_MISMATCH),
            Map.entry("tok_mock_refund_fail_twice", REFUND_FAIL_TWICE),
            Map.entry("tok_mock_refund_fail_always", REFUND_FAIL_ALWAYS),
            Map.entry("tok_mock_refund_timeout_refunded", REFUND_TIMEOUT_REFUNDED),
            Map.entry("tok_mock_refund_processing", REFUND_PROCESSING),
            Map.entry("tok_mock_recon_missing_local", RECON_MISSING_LOCAL),
            Map.entry("tok_mock_recon_missing_psp", RECON_MISSING_PSP),
            Map.entry("tok_mock_recon_amount_mismatch", RECON_AMOUNT_MISMATCH),
            Map.entry("tok_mock_recon_status_mismatch", RECON_STATUS_MISMATCH));

    static MockPspTokenBehavior fromToken(String paymentMethodToken) {
        if (paymentMethodToken == null) {
            return UNRECOGNIZED;
        }
        return BY_TOKEN.getOrDefault(paymentMethodToken, UNRECOGNIZED);
    }
}
