package io.github.joe830507.mercato.libs.outbox;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Deterministic, thread-safe controllable UTC {@link Clock} for tests (no {@code Thread.sleep}).
 */
final class MutableClock extends Clock {

    private final AtomicReference<Instant> current;

    MutableClock(Instant initial) {
        this.current = new AtomicReference<>(initial);
    }

    void advance(Duration duration) {
        current.updateAndGet(t -> t.plus(duration));
    }

    void set(Instant instant) {
        current.set(instant);
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return this;
    }

    @Override
    public Instant instant() {
        return current.get();
    }
}
