package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import java.util.Objects;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tells a staff member who they are and what they may do.
 */
@RestController
public class AdminMeController {

    private final ActorContext actorContext;

    public AdminMeController(ActorContext actorContext) {
        this.actorContext = Objects.requireNonNull(actorContext, "actorContext must not be null");
    }

    @GetMapping("/api/v1/admin/me")
    @PreAuthorize("hasAuthority('" + Permissions.IAM_SELF_READ + "')")
    public MeResponse me() {
        return MeResponse.of(actorContext.requireStaff());
    }
}
