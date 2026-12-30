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
     * Requires the current actor to hold the {@code PLATFORM}-scoped permission; otherwise access is
     * denied (HTTP 403).
     */
    AuthenticatedActor requirePermission(String code);

    /**
     * Requires the current actor to hold the permission scoped to the given seller; otherwise access is
     * denied (HTTP 403). A {@code PLATFORM}-scoped permission does not count. Tokens carry no
     * {@code SELLER}-scoped permission, so this always denies unless permissions come from the database.
     */
    AuthenticatedActor requirePermission(String code, String sellerId);

    /**
     * Verifies that the currently authenticated buyer owns the target resource.
     * Throws {@link ResourceNotFoundException} (HTTP 404) when the buyer does not match,
     * avoiding leaking whether another buyer's resource exists.
     */
    void assertBuyerOwnership(String ownerSubjectId);
}
