package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.CatalogText;
import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.search.api.InvalidSearchException;
import io.github.joe830507.mercato.search.api.ProductPage;
import io.github.joe830507.mercato.search.api.ProductQuery;
import io.github.joe830507.mercato.search.api.ProductSort;
import io.github.joe830507.mercato.search.api.SearchModuleApi;
import io.github.joe830507.mercato.search.api.SearchUnavailableException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class SearchService implements SearchModuleApi {

    private static final Logger log = LoggerFactory.getLogger(SearchService.class);
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final int REBUILD_PAGE_SIZE = 500;

    private final ProductIndexRepository repository;
    private final CategoryIndexRepository categories;
    private final CatalogModuleApi catalog;
    private final InventoryModuleApi inventory;
    private final TransactionTemplate readTransaction;
    private final TransactionTemplate pageTransaction;
    private final int rebuildPageSize;

    @Autowired
    SearchService(
            ProductIndexRepository repository,
            CategoryIndexRepository categories,
            CatalogModuleApi catalog,
            InventoryModuleApi inventory,
            PlatformTransactionManager transactionManager) {
        this(repository, categories, catalog, inventory, transactionManager, REBUILD_PAGE_SIZE);
    }

    SearchService(
            ProductIndexRepository repository,
            CategoryIndexRepository categories,
            CatalogModuleApi catalog,
            InventoryModuleApi inventory,
            PlatformTransactionManager transactionManager,
            int rebuildPageSize) {
        this.repository = repository;
        this.categories = categories;
        this.catalog = catalog;
        this.inventory = inventory;
        this.rebuildPageSize = rebuildPageSize;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
        this.pageTransaction = new TransactionTemplate(transactionManager);
        this.pageTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // rewritePage relies on every statement seeing what was committed before it started.
        this.pageTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Override
    public ProductPage search(ProductQuery query) {
        validate(query);
        boolean hasKeyword = !isBlank(query.keyword());
        String categoryId = isBlank(query.categoryId()) ? null : query.categoryId();
        String brandKey = isBlank(query.brand()) ? null : CatalogText.normalize(query.brand());
        ProductSort sort = Objects.requireNonNullElse(query.sort(), ProductSort.RELEVANCE);
        if (sort == ProductSort.RELEVANCE && !hasKeyword) {
            sort = ProductSort.NEWEST; // nothing to rank by, and this order has an index
        }
        String keyword = hasKeyword ? SearchText.normalize(query.keyword()) : "";
        int conditions = Objects.hash(
                hasKeyword, keyword, categoryId, brandKey, query.minPriceMinor(), query.maxPriceMinor(), sort.name());
        SearchCursor after = query.cursor() == null ? null : SearchCursor.decode(query.cursor(), conditions);
        if (hasKeyword && keyword.isEmpty()) {
            return new ProductPage(List.of(), null); // only punctuation or symbols, which are never indexed
        }

        ProductSort order = sort;
        List<ProductIndexRepository.Row> rows = readTransaction.execute(tx -> repository.search(
                // One row more than asked for tells whether there is a next page.
                new ProductIndexRepository.Criteria(
                        keyword, categories.findByTerms(SearchText.terms(keyword)), categoryId, brandKey,
                        query.minPriceMinor(), query.maxPriceMinor(), order, after, query.size() + 1)));
        boolean hasNext = rows.size() > query.size();
        List<ProductIndexRepository.Row> page = hasNext ? rows.subList(0, query.size()) : rows;
        String nextCursor = hasNext
                ? cursorAfter(page.getLast(), conditions)
                : null;
        Set<String> inStock = inStockSkuIds(page);
        return new ProductPage(page.stream().map(row -> row.hit(inStock)).toList(), nextCursor);
    }

    /** Stock changes too often to be indexed, so it is read for each page. */
    private Set<String> inStockSkuIds(List<ProductIndexRepository.Row> page) {
        List<String> skuIds = page.stream().flatMap(row -> row.activeSkuIds().stream()).collect(Collectors.toList());
        if (skuIds.isEmpty()) {
            return Set.of();
        }
        try {
            return inventory.findInStockSkuIds(skuIds);
        } catch (RuntimeException ex) {
            throw new SearchUnavailableException("Stock information is currently unavailable", ex);
        }
    }

    private static String cursorAfter(ProductIndexRepository.Row last, int conditions) {
        return new SearchCursor(last.rank(), last.sortKey(), last.productId()).encode(conditions);
    }

    private static void validate(ProductQuery query) {
        requireText(query.keyword(), "keyword", ProductQuery.MAX_KEYWORD_LENGTH);
        requireText(query.brand(), "brand", ProductQuery.MAX_BRAND_LENGTH);
        requireNoControlCharacters(query.categoryId(), "categoryId");
        if (!isBlank(query.categoryId()) && !ID.matcher(query.categoryId()).matches()) {
            throw new InvalidSearchException("categoryId is malformed");
        }
        if ((query.minPriceMinor() != null && query.minPriceMinor() < 0)
                || (query.maxPriceMinor() != null && query.maxPriceMinor() < 0)) {
            throw new InvalidSearchException("prices must not be negative");
        }
        if (query.minPriceMinor() != null && query.maxPriceMinor() != null
                && query.minPriceMinor() > query.maxPriceMinor()) {
            throw new InvalidSearchException("minPriceMinor must not be greater than maxPriceMinor");
        }
        if (query.size() < 1 || query.size() > ProductQuery.MAX_SIZE) {
            throw new InvalidSearchException("size must be between 1 and " + ProductQuery.MAX_SIZE);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || CatalogText.trim(value).isEmpty();
    }

    private static void requireText(String value, String name, int maxLength) {
        requireNoControlCharacters(value, name);
        if (value != null && value.codePointCount(0, value.length()) > maxLength) {
            throw new InvalidSearchException(name + " must not be longer than " + maxLength + " characters");
        }
    }

    private static void requireNoControlCharacters(String value, String name) {
        if (value != null && value.chars().anyMatch(Character::isISOControl)) {
            throw new InvalidSearchException(name + " must not contain control characters");
        }
    }

    @Override
    public long rebuildIndex() {
        // Categories first: they are few, and keywords find products by them as soon as those are written.
        pageTransaction.executeWithoutResult(tx -> rewriteCategories());
        long written = 0;
        String after = "";
        while (after != null) {
            List<String> productIds = catalog.listProductIds(after, rebuildPageSize);
            String from = after;
            String upTo = productIds.size() < rebuildPageSize ? null : productIds.getLast();
            written += pageTransaction.execute(tx -> rewritePage(from, upTo, productIds));
            after = upTo;
        }
        log.info("Search index rebuilt: products={}", written);
        return written;
    }

    /**
     * The rows are locked <em>before</em> the catalog is read, so what is read cannot be older than any of
     * them. A category added by an event meanwhile is not among them and is not marked as deleted.
     */
    private void rewriteCategories() {
        repository.lockRebuild();
        Set<String> leftover = new HashSet<>(categories.lockAll());
        for (Category category : catalog.listCategories()) {
            categories.rewrite(category.categoryId(), category.version(), category.name());
            leftover.remove(category.categoryId());
        }
        categories.markDeleted(leftover);
    }

    /**
     * Replaces all entries in {@code (after, upTo]} in one transaction, so searches see either the old
     * or the new ones. The catalog is read again <em>after</em> the old entries are deleted: any event
     * already applied to them was committed in the catalog before, so what is read cannot be older. An
     * event arriving meanwhile waits for the deleted row, or wins or loses by version as usual.
     */
    private int rewritePage(String after, String upTo, List<String> productIds) {
        repository.lockRebuild();
        Set<String> toWrite = new HashSet<>(productIds);
        toWrite.addAll(repository.deleteRange(after, upTo));
        List<ProductSnapshot> products = catalog.findProducts(toWrite);
        products.forEach(repository::upsertIfNewer);
        return products.size();
    }
}
