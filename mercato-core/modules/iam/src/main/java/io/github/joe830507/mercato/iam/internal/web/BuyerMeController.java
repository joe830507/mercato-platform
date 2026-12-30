package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import java.util.Objects;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Buyer identity endpoints enforcing {@code mercato-buyer} realm isolation and buyer ownership checks.
 */
@RestController
@RequestMapping("/api/v1")
public class BuyerMeController {

    private final ActorContext actorContext;

    public BuyerMeController(ActorContext actorContext) {
        this.actorContext = Objects.requireNonNull(actorContext, "actorContext must not be null");
    }

    @GetMapping("/me")
    @PreAuthorize("hasAuthority('" + Permissions.IAM_SELF_READ + "')")
    public MeResponse me() {
        return MeResponse.of(actorContext.requireBuyer());
    }

    @GetMapping("/buyers/{buyerId}/profile")
    @PreAuthorize("hasAuthority('" + Permissions.IAM_SELF_READ + "')")
    public MeResponse buyerProfile(@PathVariable String buyerId) {
        actorContext.assertBuyerOwnership(buyerId);
        return MeResponse.of(actorContext.requireBuyer());
    }
}
