package io.github.joe830507.mercato.catalog.api;

import java.util.List;

/**
 * The {@code data} of {@link CatalogEvents#CATEGORY_CHANGED}: a category at one version.
 *
 * @param parentId {@code null} for a root category
 * @param version increases by one with every change, deletion included
 * @param deleted marks the last event of a category; its ID is never used again
 */
public record CategorySnapshot(
        String categoryId, String parentId, String name, List<String> path, long version, boolean deleted) {

    /** Rejects incomplete or overlong event data; the catalog itself never produces any. */
    public CategorySnapshot {
        EventText.require(categoryId, EventText.MAX_ID, "categoryId");
        EventText.requireOptional(parentId, EventText.MAX_ID, "parentId");
        EventText.require(name, EventText.MAX_CATEGORY_NAME, "name");
        path = List.copyOf(path);
        path.forEach(id -> EventText.require(id, EventText.MAX_ID, "path"));
        if (version < 1) {
            throw new IllegalArgumentException("version must be positive");
        }
        if (path.isEmpty() || !path.getLast().equals(categoryId)) {
            throw new IllegalArgumentException("path must end with categoryId");
        }
    }
}
