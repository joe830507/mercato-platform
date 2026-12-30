package io.github.joe830507.mercato.iam.internal.security;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.ResourceNotFoundException;
import java.util.Optional;
import java.util.Set;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Resolves the {@link AuthenticatedActor} from Spring Security's {@link SecurityContextHolder}.
 */
@Component
public class SpringSecurityActorContext implements ActorContext {

    @Override
    public Optional<AuthenticatedActor> currentActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return Optional.empty();
        }
        if (authentication.getDetails() instanceof AuthenticatedActor actor) {
            return Optional.of(actor);
        }
        return Optional.empty();
    }

    @Override
    public AuthenticatedActor requireBuyer() {
        AuthenticatedActor actor = currentActor()
                .orElseThrow(() -> new AccessDeniedException("Buyer authentication is required"));
        if (!actor.isBuyer()) {
            throw new AccessDeniedException("Buyer role is required");
        }
        return actor;
    }

    @Override
    public AuthenticatedActor requireStaff() {
        AuthenticatedActor actor = currentActor()
                .orElseThrow(() -> new AccessDeniedException("Staff authentication is required"));
        if (!actor.isStaff()) {
            throw new AccessDeniedException("Staff role is required");
        }
        return actor;
    }

    @Override
    public AuthenticatedActor requirePermission(String code) {
        requireText(code, "code");
        AuthenticatedActor actor = currentActor()
                .orElseThrow(() -> new AccessDeniedException("Authentication is required"));
        if (!actor.permissions().contains(code)) {
            throw new AccessDeniedException("Permission is required: " + code);
        }
        return actor;
    }

    @Override
    public AuthenticatedActor requirePermission(String code, String sellerId) {
        requireText(code, "code");
        requireText(sellerId, "sellerId");
        AuthenticatedActor actor = currentActor()
                .orElseThrow(() -> new AccessDeniedException("Authentication is required"));
        if (!actor.sellerPermissions().getOrDefault(sellerId, Set.of()).contains(code)) {
            throw new AccessDeniedException("Seller-scoped permission is required: " + code);
        }
        return actor;
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be null or blank");
        }
    }

    @Override
    public void assertBuyerOwnership(String ownerSubjectId) {
        AuthenticatedActor buyer = requireBuyer();
        if (ownerSubjectId == null || !buyer.subjectId().equals(ownerSubjectId)) {
            throw new ResourceNotFoundException("Resource not found");
        }
    }
}
