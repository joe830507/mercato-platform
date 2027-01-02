package io.github.joe830507.mercato.cart.internal;

import io.github.joe830507.mercato.cart.internal.CartMetrics.Deduction;
import io.github.joe830507.mercato.cart.internal.CartMetrics.Dependency;
import io.github.joe830507.mercato.cart.internal.CartMetrics.Operation;
import io.github.joe830507.mercato.cart.internal.CartMetrics.Rejection;
import io.github.joe830507.mercato.cart.internal.CartRepository.Line;
import io.github.joe830507.mercato.cart.internal.CartView.Warning;
import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.SkuOffer;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The cart's rules (docs/design/cart.md, sections 3 and 4). Adding is not idempotent, so a {@code 409} or
 * {@code 503} must mean that nothing was written: responses are composed before the commit, and nothing is
 * looked up after it.
 */
@Service
class CartService {

    private static final Logger log = LoggerFactory.getLogger(CartService.class);
    private static final String CURRENCY = "TWD";

    private final CartRepository repository;
    private final CatalogModuleApi catalog;
    private final InventoryModuleApi inventory;
    private final CartLimits limits;
    private final CartMetrics metrics;
    private final Clock clock;
    private final UuidV7Generator ids;
    private final TransactionTemplate writes;
    private final TransactionTemplate reads;

    CartService(CartRepository repository, CatalogModuleApi catalog, InventoryModuleApi inventory, CartLimits limits,
            CartMetrics metrics, Clock clock, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.catalog = catalog;
        this.inventory = inventory;
        this.limits = limits;
        this.metrics = metrics;
        this.clock = clock;
        this.ids = new UuidV7Generator(clock);
        this.writes = new TransactionTemplate(transactionManager);
        this.reads = new TransactionTemplate(transactionManager);
        this.reads.setReadOnly(true);
    }

    /** What is known about some SKUs right now. */
    private static final class Lookup {

        final Set<String> asked = new HashSet<>();
        final Map<String, SkuOffer> offers = new HashMap<>();
        final Map<String, Integer> available = new HashMap<>();
    }

    static CartProblem overLimit() {
        return CartProblem.invalid("quantity", "LIMIT_EXCEEDED", "quantity is above the limit of one SKU");
    }

    CartView view(String buyerId) {
        return reads.execute(tx -> {
            repository.limitReads();
            // The cart first: an older price must not be compared with a newer base price.
            List<Line> lines = repository.lines(buyerId);
            Lookup lookup = new Lookup();
            if (!lines.isEmpty()) {
                Set<String> skuIds = skuIds(lines);
                findOffers(lookup, skuIds, Operation.VIEW);
                findStocks(lookup, skuIds, Operation.VIEW);
            }
            return compose(lines, lookup);
        });
    }

    CartView add(String buyerId, String skuId, int quantity) {
        Lookup lookup = reads.execute(tx -> {
            repository.limitReads();
            Set<String> skuIds = skuIds(repository.lines(buyerId));
            skuIds.add(skuId);
            Lookup found = new Lookup();
            findOffers(found, skuIds, Operation.ADD);
            requireBuyable(found, skuId);
            findStocks(found, skuIds, Operation.ADD);
            return found;
        });
        return write(Operation.ADD, () -> {
            Instant now = clock.instant();
            repository.createCartIfAbsent("crt_" + ids.generate(), buyerId, now);
            String cartId = repository.lockCart(buyerId).orElseThrow();
            List<Line> lines = repository.lines(buyerId);
            if (lookUpAgain(lookup, lines, Operation.ADD).contains(skuId)) {
                requireBuyable(lookup, skuId);
            }
            Optional<Line> current = line(lines, skuId);
            if (current.isPresent()) {
                if ((long) current.get().quantity() + quantity > limits.maxQtyPerSku()) {
                    throw CartProblem.limitExceeded(
                            Rejection.QTY_PER_SKU, limits.maxQtyPerSku(), current.get().quantity(), skuId);
                }
            } else if (lines.size() >= limits.maxDistinctSkus()) {
                throw CartProblem.limitExceeded(
                        Rejection.DISTINCT_SKUS, limits.maxDistinctSkus(), lines.size(), skuId);
            }
            var sku = lookup.offers.get(skuId).sku();
            repository.add(cartId, new Line(skuId, quantity, sku.priceMinor(), sku.currency(), sku.priceVersion()), now);
            return compose(repository.lines(buyerId), lookup);
        });
    }

    CartView setQuantity(String buyerId, String skuId, int quantity) {
        Lookup lookup = reads.execute(tx -> {
            repository.limitReads();
            List<Line> lines = repository.lines(buyerId);
            if (line(lines, skuId).isEmpty()) {
                throw CartProblem.notInCart();
            }
            Lookup found = new Lookup();
            findOffers(found, skuIds(lines), Operation.UPDATE);
            findStocks(found, skuIds(lines), Operation.UPDATE);
            return found;
        });
        return write(Operation.UPDATE, () -> {
            String cartId = repository.lockCart(buyerId).orElseThrow(CartProblem::notInCart);
            List<Line> lines = repository.lines(buyerId);
            int current = line(lines, skuId).orElseThrow(CartProblem::notInCart).quantity();
            int max = limits.maxQtyPerSku();
            if (quantity > current && quantity > max) {
                throw current > max
                        ? CartProblem.limitExceeded(Rejection.QTY_PER_SKU, max, current, skuId)
                        : overLimit();
            }
            lookUpAgain(lookup, lines, Operation.UPDATE);
            repository.setQuantity(cartId, skuId, quantity, clock.instant());
            return compose(repository.lines(buyerId), lookup);
        });
    }

    /** Looks nothing up, so that a buyer can tidy the cart while catalog or inventory are down. */
    void remove(String buyerId, String skuId) {
        write(Operation.REMOVE, () -> {
            repository.lockCart(buyerId).ifPresent(cartId -> repository.remove(cartId, skuId, clock.instant()));
            return null;
        });
    }

    void clear(String buyerId) {
        write(Operation.CLEAR, () -> {
            repository.lockCart(buyerId).ifPresent(cartId -> repository.clear(cartId, clock.instant()));
            return null;
        });
    }

    /**
     * Takes what an order bought out of the buyer's cart, in the transaction of the event's consumer, which has
     * set the timeouts. A buyer without a cart is not given one.
     */
    Deduction deductItems(String buyerId, List<OrderCreated.Item> items) {
        Optional<String> cartId = repository.lockCart(buyerId);
        if (cartId.isEmpty()) {
            return Deduction.NOTHING_TO_DEDUCT;
        }
        Instant now = clock.instant();
        boolean changed = false;
        for (OrderCreated.Item item : items) {
            changed |= repository.deduct(cartId.get(), item.skuId(), item.quantity(), now);
        }
        return changed ? Deduction.DEDUCTED : Deduction.NOTHING_TO_DEDUCT;
    }

    /** Runs {@code work} in a short transaction. A failure after it is done can only be the commit's. */
    private <T> T write(Operation operation, Supplier<T> work) {
        boolean[] committing = {false};
        try {
            return writes.execute(tx -> {
                repository.limitWrites();
                T result = work.get();
                committing[0] = true;
                return result;
            });
        } catch (RuntimeException ex) {
            if (committing[0]) {
                throw new CommitOutcomeUnknownException(ex);
            }
            metrics.countLockTimeout(operation, ex);
            throw ex;
        }
    }

    /**
     * Under the lock, looks up what another device added meanwhile, and what it added at a newer price than the
     * one read before. These are plain reads of the same database on the same connection.
     *
     * @return the SKUs looked up again
     */
    private Set<String> lookUpAgain(Lookup lookup, List<Line> lines, Operation operation) {
        Set<String> stale = lines.stream()
                .filter(line -> {
                    SkuOffer offer = lookup.offers.get(line.skuId());
                    return !lookup.asked.contains(line.skuId())
                            || offer != null && offer.sku().priceVersion() < line.addedPriceVersion();
                })
                .map(Line::skuId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!stale.isEmpty()) {
            metrics.lateLookup();
            stale.forEach(skuId -> {
                lookup.offers.remove(skuId);
                lookup.available.remove(skuId);
            });
            findOffers(lookup, stale, operation);
            findStocks(lookup, stale, operation);
        }
        return stale;
    }

    private void findOffers(Lookup lookup, Collection<String> skuIds, Operation operation) {
        List<SkuOffer> offers = ask(Dependency.CATALOG, operation, () -> catalog.findSkus(skuIds));
        offers.forEach(offer -> lookup.offers.put(offer.sku().skuId(), offer));
        lookup.asked.addAll(skuIds);
    }

    private void findStocks(Lookup lookup, Collection<String> skuIds, Operation operation) {
        List<StockLevel> stocks = ask(Dependency.INVENTORY, operation, () -> inventory.findStocks(skuIds));
        stocks.forEach(stock -> lookup.available.put(stock.skuId(), stock.availableQty()));
    }

    /** A failure of another module is never read as "out of stock" or as the buyer's mistake. */
    private <T> T ask(Dependency dependency, Operation operation, Supplier<T> query) {
        try {
            return query.get();
        } catch (RuntimeException ex) {
            metrics.dependencyFailed(dependency, operation);
            throw CartProblem.unavailable(ex);
        }
    }

    private static void requireBuyable(Lookup lookup, String skuId) {
        SkuOffer offer = lookup.offers.get(skuId);
        if (offer == null || !offer.available()) {
            throw CartProblem.itemUnavailable(skuId);
        }
    }

    private static Optional<Line> line(List<Line> lines, String skuId) {
        return lines.stream().filter(line -> line.skuId().equals(skuId)).findFirst();
    }

    private static Set<String> skuIds(List<Line> lines) {
        return lines.stream().map(Line::skuId).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private CartView compose(List<Line> lines, Lookup lookup) {
        List<CartView.Item> items = new ArrayList<>(lines.size());
        long totalQuantity = 0;
        Long total = 0L;
        for (Line line : lines) {
            totalQuantity += line.quantity();
            SkuOffer offer = lookup.offers.get(line.skuId());
            if (offer == null) {
                items.add(new CartView.Item(line.skuId(), null, null, null, null, null, line.quantity(),
                        line.addedPriceMinor(), line.addedCurrency(), null, null, null,
                        List.of(Warning.ITEM_UNAVAILABLE)));
                continue;
            }
            var sku = offer.sku();
            int available = lookup.available.getOrDefault(line.skuId(), 0);
            List<Warning> warnings = new ArrayList<>(3);
            if (!offer.available()) {
                warnings.add(Warning.ITEM_UNAVAILABLE);
            }
            if (sku.priceMinor() != line.addedPriceMinor() || !sku.currency().equals(line.addedCurrency())) {
                warnings.add(Warning.PRICE_CHANGED);
            }
            if (available <= 0) {
                warnings.add(Warning.OUT_OF_STOCK);
            } else if (available < line.quantity()) {
                warnings.add(Warning.INSUFFICIENT_STOCK);
            }
            Long subtotal = null;
            try {
                subtotal = Math.multiplyExact(sku.priceMinor(), (long) line.quantity());
                if (total != null && offer.available() && available > 0) {
                    total = Math.addExact(total, subtotal);
                }
            } catch (ArithmeticException ex) {
                total = null;
                log.error("Cart amount overflow (sku_id={}, correlation_id={})",
                        line.skuId(), CorrelationId.current(), ex);
            }
            items.add(new CartView.Item(line.skuId(), offer.productId(), offer.productTitle(), sku.specName(),
                    sku.attributes(), sku.imageUrl(), line.quantity(), line.addedPriceMinor(), line.addedCurrency(),
                    sku.priceMinor(), sku.currency(), subtotal, List.copyOf(warnings)));
        }
        return new CartView(items, items.size(), totalQuantity, total, CURRENCY, limits);
    }
}
