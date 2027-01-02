package io.github.joe830507.mercato.payment.internal.gateway;

import java.time.Instant;
import java.util.Optional;
import org.springframework.http.HttpHeaders;

/** Turns one provider's signed request into our own notification. Makes no remote call. */
public interface WebhookAdapter {

    String provider();

    /** Empty when a header is missing, malformed, out of the time window, or no secret matches. */
    Optional<VerifiedWebhook> verify(HttpHeaders headers, byte[] rawBody, Instant now);
}
