package io.github.joe830507.mercato.libs.outbox;

import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Optional scheduled poller for {@link OutboxRelay}. Only registered when
 * {@code mercato.outbox.relay-scheduling-enabled=true} so tests can drive {@link OutboxRelay}
 * deterministically with an injected {@link java.time.Clock}.
 */
final class OutboxRelayScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private final OutboxRelay outboxRelay;

    OutboxRelayScheduler(OutboxRelay outboxRelay) {
        this.outboxRelay = Objects.requireNonNull(outboxRelay, "outboxRelay must not be null");
    }

    @Scheduled(fixedDelayString = "${mercato.outbox.poll-interval:500ms}")
    void poll() {
        try {
            outboxRelay.pollOnce();
        } catch (Exception ex) {
            log.error("Scheduled outbox relay poll failed: error={}", ex.getMessage(), ex);
        }
    }
}
