package io.github.joe830507.mercato.catalog.api;

/** @param parentId {@code null} for a root category; cannot be changed later */
public record NewCategory(String categoryId, String parentId, String name) {
}
