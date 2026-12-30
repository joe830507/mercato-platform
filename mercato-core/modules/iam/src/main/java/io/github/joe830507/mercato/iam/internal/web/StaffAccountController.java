package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.account.AccountDetail;
import io.github.joe830507.mercato.iam.internal.account.NewStaffAccount;
import io.github.joe830507.mercato.iam.internal.account.NewStaffAccount.InvalidRoleException;
import io.github.joe830507.mercato.iam.internal.account.StaffAccountService;
import io.github.joe830507.mercato.iam.internal.sync.InvalidEmailException;
import io.github.joe830507.mercato.iam.internal.web.InvalidFieldException.Code;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Lets administrators create staff accounts. */
@RestController
@RequestMapping("/api/v1/admin/iam/staff-accounts")
@ConditionalOnAdminApi
class StaffAccountController {

    private static final int MAX_EMAIL_LENGTH = 256;
    private static final int MAX_DISPLAY_NAME_LENGTH = 128;
    /** Only catches obvious mistakes; Keycloak decides whether it accepts the address. */
    private static final Pattern EMAIL = Pattern.compile("[^\\s\\p{Cntrl}@]+@[^\\s\\p{Cntrl}@]+");
    private static final String PLATFORM = "PLATFORM";

    private final StaffAccountService staffAccounts;
    private final ActorContext actorContext;

    StaffAccountController(StaffAccountService staffAccounts, ActorContext actorContext) {
        this.staffAccounts = staffAccounts;
        this.actorContext = actorContext;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasAuthority('" + Permissions.IAM_ACCOUNT_CREATE + "') and hasAuthority('"
            + Permissions.IAM_ROLE_MANAGE + "')")
    AccountDetail create(@RequestBody CreateStaffAccountRequest request) {
        var account = new NewStaffAccount(request.validEmail(), request.validDisplayName(), request.validRoleIds());
        String reason = new ReasonRequest(request.reason()).validReason();
        try {
            return staffAccounts.create(account, actorContext.requireStaff(), reason);
        } catch (InvalidEmailException ex) {
            throw invalidEmail();
        } catch (InvalidRoleException ex) {
            throw new InvalidFieldException("roles[" + ex.index() + "].roleId", Code.INVALID_VALUE, ex.getMessage());
        }
    }

    private static InvalidFieldException invalidEmail() {
        return new InvalidFieldException("email", Code.INVALID_FORMAT, "email is not a valid address");
    }

    record CreateStaffAccountRequest(String email, String displayName, List<RoleGrant> roles, String reason) {

        record RoleGrant(UUID roleId, String scopeType, String scopeId) {
        }

        String validEmail() {
            if (email == null || email.isBlank()) {
                throw new InvalidFieldException("email", Code.REQUIRED, "email is required");
            }
            String stripped = email.strip();
            if (stripped.length() > MAX_EMAIL_LENGTH) {
                throw new InvalidFieldException("email", Code.TOO_LONG,
                        "email must not exceed " + MAX_EMAIL_LENGTH + " characters");
            }
            if (!EMAIL.matcher(stripped).matches()) {
                throw invalidEmail();
            }
            return stripped;
        }

        /** Optional, so a blank name counts as none. */
        String validDisplayName() {
            if (displayName == null || displayName.isBlank()) {
                return null;
            }
            String stripped = displayName.strip();
            if (stripped.chars().anyMatch(Character::isISOControl)) {
                throw new InvalidFieldException("displayName", Code.INVALID_FORMAT,
                        "displayName must not contain control characters");
            }
            if (stripped.codePointCount(0, stripped.length()) > MAX_DISPLAY_NAME_LENGTH) {
                throw new InvalidFieldException("displayName", Code.TOO_LONG,
                        "displayName must not exceed " + MAX_DISPLAY_NAME_LENGTH + " characters");
            }
            return stripped;
        }

        /** The admin API only supports {@code PLATFORM} for now, which never has a scope id. */
        List<UUID> validRoleIds() {
            if (roles == null || roles.isEmpty()) {
                throw new InvalidFieldException("roles", Code.REQUIRED, "roles must not be empty");
            }
            List<UUID> roleIds = new ArrayList<>();
            for (int i = 0; i < roles.size(); i++) {
                RoleGrant role = roles.get(i);
                String field = "roles[" + i + "]";
                if (role == null || role.roleId() == null) {
                    throw new InvalidFieldException(field + ".roleId", Code.REQUIRED, "roleId is required");
                }
                if (role.scopeType() == null) {
                    throw new InvalidFieldException(field + ".scopeType", Code.REQUIRED, "scopeType is required");
                }
                if (!PLATFORM.equals(role.scopeType())) {
                    throw new InvalidFieldException(field + ".scopeType", Code.INVALID_VALUE,
                            "scopeType must be " + PLATFORM);
                }
                if (role.scopeId() != null) {
                    throw new InvalidFieldException(field + ".scopeId", Code.INVALID_VALUE,
                            "scopeId must be null for " + PLATFORM);
                }
                if (roleIds.contains(role.roleId())) {
                    throw new InvalidFieldException(field + ".roleId", Code.INVALID_VALUE, "roleId is repeated");
                }
                roleIds.add(role.roleId());
            }
            return roleIds;
        }
    }
}
