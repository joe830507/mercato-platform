package io.github.joe830507.mercato.catalog.api;

import java.util.List;

/**
 * @param parentId {@code null} for a root category
 * @param path every ancestor from the root down to this category, itself included
 * @param version the {@code expectedVersion} of the next rename or deletion
 */
public record Category(String categoryId, String parentId, String name, List<String> path, long version) {
}
