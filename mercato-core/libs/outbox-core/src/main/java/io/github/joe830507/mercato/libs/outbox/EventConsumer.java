package io.github.joe830507.mercato.libs.outbox;

/**
 * Local in-process consumer callback invoked by {@link InProcessEventPublisher}.
 */
@FunctionalInterface
public interface EventConsumer {

    void accept(OutboxEvent event);
}
