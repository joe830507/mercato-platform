package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.account.AccountDetail.RoleAssignment;
import io.github.joe830507.mercato.iam.internal.account.InvalidFieldException;
import io.github.joe830507.mercato.iam.internal.account.InvalidFieldException.Code;
import io.github.joe830507.mercato.iam.internal.account.Permission;
import io.github.joe830507.mercato.iam.internal.account.Role;
import io.github.joe830507.mercato.iam.internal.account.RoleAdminService;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Lets administrators create roles, change what they permit, and assign them to staff. */
@RestController
@RequestMapping("/api/v1/admin/iam")
@ConditionalOnAdminApi
class AdminRoleController {

    private static final String CAN_READ = "hasAuthority('" + Permissions.IAM_ROLE_READ + "')";
    private static final String CAN_MANAGE = "hasAuthority('" + Permissions.IAM_ROLE_MANAGE + "')";
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_DISPLAY_NAME_LENGTH = 128;
    private static final Pattern ROLE_CODE = Pattern.compile("[A-Z][A-Z0-9_]{2,63}");
    /** Names of former roles and special values in the audit log. */
    private static final Set<String> FORBIDDEN_ROLE_CODES =
            Set.of("ADMIN", "OPERATOR", "SYSTEM", "NONE", "KEYCLOAK_ADMIN");
    private static final String ROLE_CURSOR_PREFIX = "role:";
    private static final String PERMISSION_CURSOR_PREFIX = "perm:";
    private static final Pattern CURSOR_CODE = Pattern.compile("[A-Za-z0-9_:.-]{1,128}");

    private final RoleAdminService roles;
    private final ActorContext actorContext;

    AdminRoleController(RoleAdminService roles, ActorContext actorContext) {
        this.roles = roles;
        this.actorContext = actorContext;
    }

    @GetMapping("/roles")
    @PreAuthorize(CAN_READ)
    PageResponse<Role> listRoles(
            @RequestParam(defaultValue = "20") int size, @RequestParam(required = false) String cursor) {
        return page(size, cursor, ROLE_CURSOR_PREFIX, roles::findRoles, Role::roleCode);
    }

    @GetMapping("/permissions")
    @PreAuthorize(CAN_READ)
    PageResponse<Permission> listPermissions(
            @RequestParam(defaultValue = "20") int size, @RequestParam(required = false) String cursor) {
        return page(size, cursor, PERMISSION_CURSOR_PREFIX, roles::findPermissions, Permission::permissionCode);
    }

    @PostMapping("/roles")
    @PreAuthorize(CAN_MANAGE)
    @ResponseStatus(HttpStatus.CREATED)
    Role create(@RequestBody CreateRoleRequest request) {
        String reason = validReason(request.reason());
        String displayName = validDisplayName(request.displayName());
        List<String> permissionCodes = required("permissionCodes", request.permissionCodes());
        if (permissionCodes.isEmpty()) {
            throw new InvalidFieldException("permissionCodes", Code.REQUIRED, "permissionCodes must not be empty");
        }
        return roles.create(validRoleCode(request.roleCode()), displayName, permissionCodes,
                actorContext.requireStaff(), reason);
    }

    @PutMapping("/roles/{roleId}/permissions")
    @PreAuthorize(CAN_MANAGE)
    Role replacePermissions(@PathVariable UUID roleId, @RequestBody ReplacePermissionsRequest request) {
        String reason = validReason(request.reason());
        long expectedVersion = required("expectedVersion", request.expectedVersion());
        if (expectedVersion < 1) {
            throw new InvalidFieldException("expectedVersion", Code.INVALID_VALUE, "expectedVersion must be at least 1");
        }
        return roles.replacePermissions(roleId, required("permissionCodes", request.permissionCodes()),
                expectedVersion, actorContext.requireStaff(), reason);
    }

    @PostMapping("/accounts/{accountId}/roles")
    @PreAuthorize(CAN_MANAGE)
    ResponseEntity<RoleAssignment> assign(@PathVariable String accountId, @RequestBody AssignRoleRequest request) {
        String reason = validReason(request.reason());
        UUID roleId = required("roleId", request.roleId());
        // Every staff role is for the whole platform. Seller roles come later (section 7.1 of the IAM design).
        if (!"PLATFORM".equals(required("scopeType", request.scopeType()))) {
            throw new InvalidFieldException("scopeType", Code.INVALID_VALUE, "scopeType must be PLATFORM");
        }
        if (request.scopeId() != null) {
            throw new InvalidFieldException("scopeId", Code.INVALID_VALUE, "scopeId must be empty for PLATFORM");
        }
        RoleAdminService.AssignmentResult result =
                roles.assign(accountId, roleId, actorContext.requireStaff(), reason);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.assignment());
    }

    @PostMapping("/accounts/{accountId}/roles/{assignmentId}/revoke")
    @PreAuthorize(CAN_MANAGE)
    RoleAdminService.Revocation revoke(
            @PathVariable String accountId, @PathVariable UUID assignmentId, @RequestBody ReasonRequest request) {
        return roles.revoke(accountId, assignmentId, actorContext.requireStaff(), request.validReason());
    }

    private static String validReason(String reason) {
        return new ReasonRequest(reason).validReason();
    }

    private static <T> T required(String field, T value) {
        if (value == null) {
            throw new InvalidFieldException(field, Code.REQUIRED, field + " is required");
        }
        return value;
    }

    private static String validRoleCode(String roleCode) {
        if (!ROLE_CODE.matcher(required("roleCode", roleCode)).matches()) {
            throw new InvalidFieldException("roleCode", Code.INVALID_FORMAT,
                    "roleCode must have 3 to 64 characters: capital letters, digits and _, starting with a letter");
        }
        if (FORBIDDEN_ROLE_CODES.contains(roleCode)) {
            throw new InvalidFieldException("roleCode", Code.INVALID_VALUE, "roleCode is not allowed");
        }
        return roleCode;
    }

    private static String validDisplayName(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            throw new InvalidFieldException("displayName", Code.REQUIRED, "displayName is required");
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

    /** The cursor holds the code of the last item. */
    private static <T> PageResponse<T> page(
            int size, String cursor, String prefix, BiFunction<String, Integer, List<T>> find, Function<T, String> code) {
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        // One extra row tells whether there is a next page.
        List<T> rows = find.apply(decodeCursor(cursor, prefix), size + 1);
        boolean hasMore = rows.size() > size;
        List<T> items = hasMore ? rows.subList(0, size) : rows;
        String nextCursor = hasMore
                ? Base64.getUrlEncoder().withoutPadding().encodeToString(
                        (prefix + code.apply(items.getLast())).getBytes(StandardCharsets.UTF_8))
                : null;
        return new PageResponse<>(items, nextCursor, hasMore);
    }

    private static String decodeCursor(String cursor, String prefix) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid cursor", ex);
        }
        if (!decoded.startsWith(prefix) || !CURSOR_CODE.matcher(decoded.substring(prefix.length())).matches()) {
            throw new IllegalArgumentException("Invalid cursor");
        }
        return decoded.substring(prefix.length());
    }

    record CreateRoleRequest(String roleCode, String displayName, List<String> permissionCodes, String reason) {
    }

    record ReplacePermissionsRequest(List<String> permissionCodes, Long expectedVersion, String reason) {
    }

    record AssignRoleRequest(UUID roleId, String scopeType, String scopeId, String reason) {
    }

    record PageResponse<T>(List<T> items, String nextCursor, boolean hasMore) {
    }
}
