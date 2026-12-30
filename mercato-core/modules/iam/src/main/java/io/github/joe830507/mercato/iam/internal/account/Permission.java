package io.github.joe830507.mercato.iam.internal.account;

/** @param reserved only {@code SUPER_ADMIN} may hold it */
public record Permission(String permissionCode, String description, boolean reserved) {
}
