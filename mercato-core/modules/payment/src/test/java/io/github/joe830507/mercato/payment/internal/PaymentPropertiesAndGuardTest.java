package io.github.joe830507.mercato.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.joe830507.mercato.payment.internal.gateway.ChargeRequest;
import io.github.joe830507.mercato.payment.internal.gateway.GuardedPaymentGateway;
import io.github.joe830507.mercato.payment.internal.gateway.IndeterminateReason;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentQuery;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentResult;
import io.github.joe830507.mercato.payment.internal.gateway.RefundQuery;
import io.github.joe830507.mercato.payment.internal.gateway.RefundRequest;
import io.github.joe830507.mercato.payment.internal.gateway.RefundResult;
import io.github.joe830507.mercato.payment.internal.gateway.SettlementPage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class PaymentPropertiesAndGuardTest {

    @Test
    void providerNoneIsAllowedWithAnyOrNoProfile() {
        assertThatCode(() -> PaymentProviderStartupGuard.validate(new MockEnvironment())).doesNotThrowAnyException();

        MockEnvironment prod = new MockEnvironment().withProperty("mercato.payment.provider", "none");
        prod.setActiveProfiles("prod");
        assertThatCode(() -> PaymentProviderStartupGuard.validate(prod)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({
            "mock, ''",
            "mock, prod",
            "mock, staging",
            "mock, 'local,prod'",
            "foo, local",
            "stripe, test"
    })
    void startupGuardRejectsInvalidProviderOrUnsafeProfiles(String provider, String profilesCsv) {
        MockEnvironment env = new MockEnvironment().withProperty("mercato.payment.provider", provider);
        if (!profilesCsv.isBlank()) {
            env.setActiveProfiles(profilesCsv.split(","));
        }
        assertThatThrownBy(() -> PaymentProviderStartupGuard.validate(env))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @CsvSource({
            "test",
            "local",
            "'local,test'"
    })
    void startupGuardAllowsMockOnlyWithLocalOrTestProfiles(String profilesCsv) {
        MockEnvironment env = new MockEnvironment().withProperty("mercato.payment.provider", "mock");
        env.setActiveProfiles(profilesCsv.split(","));
        assertThatCode(() -> PaymentProviderStartupGuard.validate(env)).doesNotThrowAnyException();
    }

    @Test
    void propertiesValidateTimeoutAndLeaseBoundsAndRedactSecrets() {
        PaymentProperties defaults = new PaymentProperties(null, null, null, null, null, null, null);
        assertThatCode(defaults::validate).doesNotThrowAnyException();
        assertThat(defaults.provider()).isEqualTo("none");
        assertThat(defaults.gateway().connectTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(defaults.gateway().timeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(defaults.refund().lease()).isEqualTo(Duration.ofMinutes(2));

        // gateway.timeout > 30s
        PaymentProperties tooLongTimeout = new PaymentProperties(
                "none", null, new PaymentProperties.Gateway(Duration.ofSeconds(2), Duration.ofSeconds(31)),
                null, null, null, null);
        assertThatThrownBy(tooLongTimeout::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must not exceed");

        // connectTimeout > timeout
        PaymentProperties badConnect = new PaymentProperties(
                "none", null, new PaymentProperties.Gateway(Duration.ofSeconds(11), Duration.ofSeconds(10)),
                null, null, null, null);
        assertThatThrownBy(badConnect::validate)
                .isInstanceOf(IllegalStateException.class);

        // refund.lease < 2 * gateway.timeout + 2 * 10s (40s for 10s timeout)
        PaymentProperties shortLease = new PaymentProperties(
                "none",
                new PaymentProperties.Charge(50),
                new PaymentProperties.Gateway(Duration.ofSeconds(2), Duration.ofSeconds(10)),
                new PaymentProperties.Query(Duration.ofHours(24)),
                new PaymentProperties.Refund(List.of(Duration.ofMinutes(1)), Duration.ofSeconds(39), Duration.ofHours(24)),
                Map.of(),
                new PaymentProperties.Reconciliation(LocalTime.of(3, 0), 7, 90));
        assertThatThrownBy(shortLease::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mercato.payment.refund.lease");

        // Exactly 40s passes
        PaymentProperties exactLease = new PaymentProperties(
                "none",
                new PaymentProperties.Charge(50),
                new PaymentProperties.Gateway(Duration.ofSeconds(2), Duration.ofSeconds(10)),
                new PaymentProperties.Query(Duration.ofHours(24)),
                new PaymentProperties.Refund(List.of(Duration.ofMinutes(1)), Duration.ofSeconds(40), Duration.ofHours(24)),
                Map.of(),
                new PaymentProperties.Reconciliation(LocalTime.of(3, 0), 7, 90));
        assertThatCode(exactLease::validate).doesNotThrowAnyException();

        // Webhook secrets max 2, blank rejected, and never included in toString or exception messages
        var webhookProvider = new PaymentProperties.WebhookProvider(List.of("super-secret-value-1", "super-secret-value-2"));
        assertThat(webhookProvider.toString())
                .doesNotContain("super-secret-value-1")
                .doesNotContain("super-secret-value-2");

        PaymentProperties threeSecrets = new PaymentProperties(
                "none", null, null, null, null,
                Map.of("mock", new PaymentProperties.WebhookProvider(List.of("sec-a", "sec-b", "sec-c"))),
                null);
        assertThatThrownBy(threeSecrets::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mercato.payment.webhook.mock.secrets")
                .hasMessageNotContaining("sec-a")
                .hasMessageNotContaining("sec-b")
                .hasMessageNotContaining("sec-c");

        PaymentProperties blankSecret = new PaymentProperties(
                "none", null, null, null, null,
                Map.of("mock", new PaymentProperties.WebhookProvider(List.of("sec-valid", "   "))),
                null);
        assertThatThrownBy(blankSecret::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mercato.payment.webhook.mock.secrets")
                .hasMessageNotContaining("sec-valid");
    }

    @Test
    void chargeRequestToStringOmitsPaymentMethodToken() {
        var req = new ChargeRequest("pay_1", "chk_1", 10000L, "TWD", "tok_probe_pci_9876");
        assertThat(req.toString())
                .contains("pay_1")
                .contains("chk_1")
                .doesNotContain("tok_probe_pci_9876");
    }

    @Test
    void guardedGatewayRejectsActiveTransactionConvertsErrorsWithoutLeakingMessageAndRejectsNullSettlement() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PaymentGateway throwingDelegate = new PaymentGateway() {
            @Override
            public String provider() {
                return "mock";
            }

            @Override
            public PaymentResult charge(ChargeRequest request) {
                throw new RuntimeException("provider error with secret token tok_probe_leak_9999");
            }

            @Override
            public PaymentResult queryPayment(PaymentQuery query) {
                return new PaymentResult.NotFound();
            }

            @Override
            public RefundResult refund(RefundRequest request) {
                return new RefundResult.NotFound();
            }

            @Override
            public RefundResult queryRefund(RefundQuery query) {
                throw new RuntimeException("refund error with tok_probe_leak_9999");
            }

            @Override
            public SettlementPage fetchSettlementRecords(Instant from, Instant to, String cursor) {
                return null;
            }
        };

        GuardedPaymentGateway guarded = new GuardedPaymentGateway(throwingDelegate, registry);

        Logger logger = (Logger) LoggerFactory.getLogger(GuardedPaymentGateway.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            // Unexpected exception -> Indeterminate(UNEXPECTED) and exception message/object must NOT be logged
            PaymentResult chargeResult = guarded.charge(
                    new ChargeRequest("pay_1", "chk_1", 10000L, "TWD", "tok_probe_leak_9999"));
            assertThat(chargeResult).isEqualTo(new PaymentResult.Indeterminate(IndeterminateReason.UNEXPECTED));
            assertThat(registry.get("mercato_payment_gateway_calls_seconds")
                    .tag("provider", "mock")
                    .tag("operation", "charge")
                    .tag("outcome", "indeterminate")
                    .timer()
                    .count()).isEqualTo(1L);

            RefundResult queryRefundResult = guarded.queryRefund(new RefundQuery("rfd_1", "mpt_1", null));
            assertThat(queryRefundResult).isEqualTo(new RefundResult.Indeterminate(IndeterminateReason.UNEXPECTED));

            assertThat(appender.list).hasSize(2);
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getFormattedMessage())
                        .contains("java.lang.RuntimeException")
                        .doesNotContain("tok_probe_leak_9999");
                assertThat(event.getThrowableProxy()).isNull();
            }
        } finally {
            logger.detachAppender(appender);
        }

        // NotFound from refund -> INVALID_RESPONSE
        RefundResult refundResult = guarded.refund(new RefundRequest("rfd_1", "pay_1", "mpt_1", 10000L, "TWD"));
        assertThat(refundResult).isEqualTo(new RefundResult.Indeterminate(IndeterminateReason.INVALID_RESPONSE));

        // Null from fetchSettlementRecords -> throws IllegalStateException and records indeterminate
        assertThatThrownBy(() -> guarded.fetchSettlementRecords(Instant.EPOCH, Instant.EPOCH.plusSeconds(60), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("returned null");
        assertThat(registry.get("mercato_payment_gateway_calls_seconds")
                .tag("provider", "mock")
                .tag("operation", "fetch_settlement_records")
                .tag("outcome", "indeterminate")
                .timer()
                .count()).isEqualTo(1L);

        // Active transaction -> IllegalStateException
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> guarded.queryPayment(new PaymentQuery("pay_1", null, Instant.EPOCH)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("active");
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }
}
