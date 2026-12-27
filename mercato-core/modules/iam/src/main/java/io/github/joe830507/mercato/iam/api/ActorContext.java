package io.github.joe830507.mercato.iam.api;

import java.util.Optional;

/**
 * Public API for resolving the authenticated actor and enforcing buyer ownership isolation.
 */
public interface ActorContext {

    Optional<AuthenticatedActor> currentActor();

    AuthenticatedActor requireBuyer();

    AuthenticatedActor requireStaff();

    /**
     * Verifies that the currently authenticated buyer owns the target resource.
     * Throws {@link ResourceNotFoundException} (HTTP 404) when the buyer does not match,
     * avoiding leaking whether another buyer's resource exists.
     */
    void assertBuyerOwnership(String ownerSubjectId);
}
