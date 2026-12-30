package io.github.joe830507.mercato.iam.internal.account;

import java.util.List;
import java.util.UUID;

/**
 * A staff account to be created. The values are already validated, except that the roles may not exist.
 *
 * @param displayName may be {@code null}
 * @param roleIds     {@code PLATFORM} roles without duplicates
 */
public record NewStaffAccount(String email, String displayName, List<UUID> roleIds) {

    /** A role does not exist or cannot be given to staff for the whole platform. */
    public static class InvalidRoleException extends RuntimeException {

        private final int index;

        InvalidRoleException(int index) {
            super("The role does not exist or cannot be assigned to staff");
            this.index = index;
        }

        /** Position in {@link NewStaffAccount#roleIds}. */
        public int index() {
            return index;
        }
    }
}
