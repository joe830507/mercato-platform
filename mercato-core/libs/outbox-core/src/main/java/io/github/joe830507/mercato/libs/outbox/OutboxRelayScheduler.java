package io.github.joe830507.mercato.libs.outbox;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Optional scheduled poller for {@link OutboxRelay}. Only registered when
 * {@code mercato.outbox.relay-scheduling-enabled=true} so tests can drive {@link OutboxRelay}
 * deterministically with an injected {@link java.time.Clock}.
 *
 * <p>Gates automatic polling behind {@link ApplicationReadyEvent} so all
 * {@code ApplicationRunner} / {@code CommandLineRunner} event subscribers finish registering
 * before scheduled ticks begin polling. Runs {@link OutboxRelay#reconcileMissingPartitions()}
 * once at startup before enabling polling and periodically thereafter as an orphan-event safety
 * net (e.g., manual DB fixes or detecting an unstopped {@code V1} instance; mixed {@code V1}/{@code V2}
 * concurrent writes are not supported).
 */
final class OutboxRelayScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private final OutboxRelay outboxRelay;
    private final AtomicBoolean applicationReady = new AtomicBoolean(false);

    OutboxRelayScheduler(OutboxRelay outboxRelay) {
        this.outboxRelay = Objects.requireNonNull(outboxRelay, "outboxRelay must not be null");
    }

    @EventListener(ApplicationReadyEvent.class)
    void onApplicationReady() {
        try {
            int reconciled = outboxRelay.reconcileMissingPartitions();
            if (reconciled > 0) {
                log.warn("Reconciled {} missing or idle outbox partition(s) on startup", reconciled);
            }
        } catch (Exception ex) {
            log.error("Startup outbox partition reconciliation failed: error={}", ex.getMessage(), ex);
        }
        applicationReady.set(true);
    }

    @Scheduled(fixedDelayString = "${mercato.outbox.poll-interval:500ms}")
    void poll() {
        if (!applicationReady.get()) {
            return;
        }
        try {
            outboxRelay.pollOnce();
        } catch (Throwable ex) {
            // Rethrow fatal non-StackOverflowError VirtualMachineError (e.g. OutOfMemoryError).
            if (ex instanceof VirtualMachineError vmError && !(ex instanceof StackOverflowError)) {
                log.error("Fatal VirtualMachineError during scheduled outbox relay poll", vmError);
                throw vmError;
            }
            log.error("Scheduled outbox relay poll failed: error={}", ex.getMessage(), ex);
        }
    }

    @Scheduled(fixedDelayString = "${mercato.outbox.reconcile-interval:5m}")
    void reconcile() {
        if (!applicationReady.get()) {
            return;
        }
        try {
            int reconciled = outboxRelay.reconcileMissingPartitions();
            if (reconciled > 0) {
                log.warn("Reconciled {} missing or idle outbox partition(s) during periodic check", reconciled);
            }
        } catch (Throwable ex) {
            if (ex instanceof VirtualMachineError vmError && !(ex instanceof StackOverflowError)) {
                log.error("Fatal VirtualMachineError during scheduled outbox partition reconciliation", vmError);
                throw vmError;
            }
            log.error("Scheduled outbox partition reconciliation failed: error={}", ex.getMessage(), ex);
        }
    }
}
