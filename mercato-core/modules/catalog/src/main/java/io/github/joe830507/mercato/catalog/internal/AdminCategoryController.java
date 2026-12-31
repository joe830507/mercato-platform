package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.internal.CatalogController.CategoryResponse;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Creating, renaming and deleting categories. They are read through {@link CatalogController}. */
@RestController
@RequestMapping("/api/v1/admin/catalog/categories")
@PreAuthorize("hasAuthority('" + Permissions.CATALOG_CATEGORY_WRITE + "')")
class AdminCategoryController {

    private final CatalogModuleApi catalog;
    private final CatalogRepository repository;
    private final AdminWrites writes;
    private final UuidV7Generator ids;

    AdminCategoryController(
            CatalogModuleApi catalog, CatalogRepository repository, AdminWrites writes, UuidV7Generator ids) {
        this.catalog = catalog;
        this.repository = repository;
        this.writes = writes;
        this.ids = ids;
    }

    record CreateCategoryRequest(String name, String parentId, String reason) {
    }

    record RenameCategoryRequest(String name, Long expectedVersion, String reason) {
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CategoryResponse create(@RequestBody CreateCategoryRequest request) {
        var command = new AdminWrites.Command("CATEGORY_CREATE", "category", null, Fields.reason(request.reason()));
        String categoryId = "cat_" + ids.generate().toString().replace("-", "");
        return writes.run(command, () -> {
            Category created =
                    catalog.createCategory(new NewCategory(categoryId, request.parentId(), request.name()));
            return new AdminWrites.Change<>(response(created), categoryId, null, audited(created), true);
        });
    }

    @PutMapping("/{categoryId}")
    CategoryResponse rename(@PathVariable String categoryId, @RequestBody RenameCategoryRequest request) {
        var command = new AdminWrites.Command(
                "CATEGORY_UPDATE", "category", categoryId, Fields.reason(request.reason()));
        long expectedVersion = expectedVersion(request.expectedVersion());
        return writes.run(command, () -> {
            // The same lock as the command takes, so this is exactly the state it changes.
            Category before = repository.lockCategory(categoryId).orElse(null);
            Category after = catalog.renameCategory(categoryId, expectedVersion, request.name());
            return new AdminWrites.Change<>(
                    response(after), categoryId, audited(before), audited(after), after.version() != before.version());
        });
    }

    @DeleteMapping("/{categoryId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String categoryId, @RequestParam(required = false) Long expectedVersion) {
        var command = new AdminWrites.Command("CATEGORY_DELETE", "category", categoryId, null);
        long version = expectedVersion(expectedVersion);
        writes.run(command, () -> {
            Category before = repository.lockCategory(categoryId).orElse(null);
            catalog.deleteCategory(categoryId, version);
            return new AdminWrites.Change<Void>(null, categoryId, audited(before), null, true);
        });
    }

    private static long expectedVersion(Long expectedVersion) {
        if (expectedVersion == null || expectedVersion < 1) {
            throw new IllegalArgumentException("expectedVersion is required and must be at least 1");
        }
        return expectedVersion;
    }

    private static CategoryResponse response(Category category) {
        return new CategoryResponse(
                category.categoryId(), category.parentId(), category.name(), category.version());
    }

    /** {@code null} only for a category that does not exist, which the command then refuses. */
    private static Map<String, Object> audited(Category category) {
        if (category == null) {
            return null;
        }
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("name", category.name());
        state.put("parentId", category.parentId());
        state.put("version", category.version());
        return state;
    }
}
