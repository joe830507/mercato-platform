package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.search.api.InvalidSearchException;
import io.github.joe830507.mercato.search.api.ProductPage;
import io.github.joe830507.mercato.search.api.ProductQuery;
import io.github.joe830507.mercato.search.api.ProductSort;
import io.github.joe830507.mercato.search.api.SearchModuleApi;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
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
    private final CatalogModuleApi catalog;
    private final TransactionTemplate readTransaction;
    private final TransactionTemplate pageTransaction;
    private final int rebuildPageSize;

    @Autowired
    SearchService(
            ProductIndexRepository repository,
            CatalogModuleApi catalog,
            PlatformTransactionManager transactionManager) {
        this(repository, catalog, transactionManager, REBUILD_PAGE_SIZE);
    }

    SearchService(
            ProductIndexRepository repository,
            CatalogModuleApi catalog,
            PlatformTransactionManager transactionManager,
            int rebuildPageSize) {
        this.repository = repository;
        this.catalog = catalog;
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
        boolean hasKeyword = query.keyword() != null && !query.keyword().isBlank();
        ProductSort sort = Objects.requireNonNullElse(query.sort(), ProductSort.RELEVANCE);
        if (sort == ProductSort.RELEVANCE && !hasKeyword) {
            sort = ProductSort.NEWEST; // nothing to rank by, and this order has an index
        }
        String keyword = hasKeyword ? SearchText.normalize(query.keyword()) : "";
        int conditions = Objects.hash(
                hasKeyword, keyword, query.categoryId(), query.minPriceMinor(), query.maxPriceMinor(), sort.name());
        SearchCursor after = query.cursor() == null ? null : SearchCursor.decode(query.cursor(), conditions);
        if (hasKeyword && keyword.isEmpty()) {
            return new ProductPage(List.of(), null); // only punctuation or symbols, which are never indexed
        }

        // One row more than asked for tells whether there is a next page.
        ProductIndexRepository.Criteria criteria = new ProductIndexRepository.Criteria(
                keyword, query.categoryId(), query.minPriceMinor(), query.maxPriceMinor(),
                sort, after, query.size() + 1);
        List<ProductIndexRepository.Row> rows = readTransaction.execute(tx -> repository.search(criteria));
        boolean hasNext = rows.size() > query.size();
        List<ProductIndexRepository.Row> page = hasNext ? rows.subList(0, query.size()) : rows;
        String nextCursor = hasNext
                ? cursorAfter(page.getLast(), conditions)
                : null;
        return new ProductPage(page.stream().map(ProductIndexRepository.Row::hit).toList(), nextCursor);
    }

    private static String cursorAfter(ProductIndexRepository.Row last, int conditions) {
        return new SearchCursor(last.rank(), last.sortKey(), last.hit().productId()).encode(conditions);
    }

    private static void validate(ProductQuery query) {
        if (query.keyword() != null && query.keyword().length() > ProductQuery.MAX_KEYWORD_LENGTH) {
            throw new InvalidSearchException(
                    "keyword must not be longer than " + ProductQuery.MAX_KEYWORD_LENGTH + " characters");
        }
        if (query.categoryId() != null && !ID.matcher(query.categoryId()).matches()) {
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

    @Override
    public long rebuildIndex() {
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
