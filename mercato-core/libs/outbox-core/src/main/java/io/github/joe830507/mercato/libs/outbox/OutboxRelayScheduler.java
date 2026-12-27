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
 * before scheduled ticks begin polling.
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
}
