package io.github.joe830507.mercato.libs.eventenvelope;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;

/**
 * RFC 9562 UUIDv7 generator with injectable {@link Clock} and 12-bit monotonic sub-millisecond
 * sequence counter ({@code rand_a}) so IDs generated within the same millisecond remain strictly
 * monotonically increasing.
 */
public final class UuidV7Generator {

    private static final int MAX_SEQUENCE = 0x0FFF; // 12 bits
    private static final long VERSION_7_BITS = 0x7000L;
    private static final long VARIANT_RFC4122_BITS = 0x8000000000000000L;
    private static final long RAND_B_MASK = 0x3FFFFFFFFFFFFFFFL;

    private final Clock clock;
    private final SecureRandom random;

    private long lastTimestampMs = -1L;
    private int sequence = 0;

    public UuidV7Generator(Clock clock) {
        this(clock, new SecureRandom());
    }

    public UuidV7Generator(Clock clock, SecureRandom random) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.random = Objects.requireNonNull(random, "random must not be null");
    }

    public synchronized UUID generate() {
        long nowMs = clock.instant().toEpochMilli();
        if (nowMs < 0) {
            throw new IllegalStateException("Clock epoch millis must be non-negative: " + nowMs);
        }

        long timestampMs;
        int seq;
        if (nowMs > lastTimestampMs) {
            timestampMs = nowMs;
            seq = 0;
        } else {
            // Same millisecond (or slight backward clock drift): increment monotonic counter.
            if (sequence < MAX_SEQUENCE) {
                timestampMs = lastTimestampMs;
                seq = sequence + 1;
            } else {
                timestampMs = lastTimestampMs + 1;
                seq = 0;
            }
        }

        lastTimestampMs = timestampMs;
        sequence = seq;

        long msb = ((timestampMs & 0xFFFFFFFFFFFFL) << 16)
                | VERSION_7_BITS
                | (seq & 0x0FFFL);

        long lsb = VARIANT_RFC4122_BITS | (random.nextLong() & RAND_B_MASK);
        return new UUID(msb, lsb);
    }

    /**
     * Extracts the 48-bit Unix epoch millisecond timestamp embedded in a UUIDv7.
     */
    public static long extractTimestampMillis(UUID uuid) {
        Objects.requireNonNull(uuid, "uuid must not be null");
        if (uuid.version() != 7) {
            throw new IllegalArgumentException("Expected UUIDv7, got version " + uuid.version());
        }
        return uuid.getMostSignificantBits() >>> 16;
    }
}
