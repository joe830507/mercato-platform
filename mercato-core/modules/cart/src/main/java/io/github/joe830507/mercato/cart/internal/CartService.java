package io.github.joe830507.mercato.cart.internal;

import io.github.joe830507.mercato.cart.api.CartDeductionLine;
import io.github.joe830507.mercato.cart.api.CartItemUnavailableException;
import io.github.joe830507.mercato.cart.api.CartItemView;
import io.github.joe830507.mercato.cart.api.CartItemWarning;
import io.github.joe830507.mercato.cart.api.CartLimitExceededException;
import io.github.joe830507.mercato.cart.api.CartModuleApi;
import io.github.joe830507.mercato.cart.api.CartView;
import io.github.joe830507.mercato.cart.internal.CartRepository.CartItemRow;
import io.github.joe830507.mercato.cart.internal.CartRepository.CartRow;
import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.SkuOffer;
import io.github.joe830507.mercato.iam.api.ResourceNotFoundException;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Shopping cart service for authenticated buyers.
 *
 * <p>Every mutation locks the buyer's {@code mercato_cart.carts} row ({@code FOR UPDATE}) inside a
 * transaction so concurrent requests for the same buyer serialize cleanly without lost updates,
 * duplicate carts, or deadlocks.
 */
@Service
class CartService implements CartModuleApi {

    private static final String DEFAULT_CURRENCY = "TWD";
    private static final int MAX_BUYER_ID_LENGTH = 128;
    private static final Pattern SKU_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final CartRepository repository;
    private final CatalogModuleApi catalog;
    private final InventoryModuleApi inventory;
    private final CartProperties properties;
    private final TransactionTemplate transaction;
    private final TransactionTemplate readOnlyTransaction;
    private final Clock clock;
    private final UuidV7Generator idGenerator;

    CartService(
            CartRepository repository,
            CatalogModuleApi catalog,
            InventoryModuleApi inventory,
            CartProperties properties,
            PlatformTransactionManager transactionManager,
            Clock clock
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.catalog = Objects.requireNonNull(catalog, "catalog must not be null");
        this.inventory = Objects.requireNonNull(inventory, "inventory must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        this.transaction = new TransactionTemplate(transactionManager);
        this.readOnlyTransaction = new TransactionTemplate(transactionManager);
        this.readOnlyTransaction.setReadOnly(true);
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.idGenerator = new UuidV7Generator(this.clock);
    }

    @Override
    public CartView getCart(String buyerId) {
        validateBuyerId(buyerId);
        return readOnlyTransaction.execute(status -> {
            Optional<CartRow> cart = repository.findCartByBuyerId(buyerId);
            if (cart.isEmpty()) {
                return emptyCart(null, buyerId, null);
            }
            CartRow row = cart.get();
            return buildCartView(row.cartId(), buyerId, row.updatedAt());
        });
    }

    @Override
    public CartView addItem(String buyerId, String skuId, int quantity) {
        validateBuyerId(buyerId);
        validateSkuId(skuId);
        int maxItemQty = properties.getMaxItemQuantity();
        validateSingleInputQuantity(quantity, maxItemQty);

        SkuOffer offer = catalog.findSkus(List.of(skuId)).stream()
                .filter(o -> o.sku().skuId().equals(skuId))
                .findFirst()
                .orElse(null);
        if (offer == null || !offer.available()) {
            throw new CartItemUnavailableException(skuId);
        }

        return transaction.execute(status -> {
            Instant nowInstant = clock.instant();
            OffsetDateTime now = OffsetDateTime.ofInstant(nowInstant, ZoneOffset.UTC);

            CartRow cart = ensureCartAndLock(buyerId, now);
            Optional<CartItemRow> existing = repository.findItem(cart.cartId(), skuId);
            requireWithinDistinctSkuLimit(cart.cartId(), skuId, existing.isEmpty());

            if (existing.isPresent()) {
                int currentQty = existing.get().quantity();
                long attempted = (long) currentQty + quantity;
                if (attempted > maxItemQty) {
                    throw new CartLimitExceededException(
                            skuId,
                            CartLimitExceededException.LimitType.MAX_ITEM_QUANTITY,
                            maxItemQty,
                            (int) Math.min(attempted, Integer.MAX_VALUE),
                            "Adding " + quantity + " to existing " + currentQty
                                    + " exceeds max quantity per SKU (" + maxItemQty + ")"
                    );
                }
                repository.updateItemOnAdd(
                        cart.cartId(),
                        skuId,
                        (int) attempted,
                        offer.sku().priceMinor(),
                        offer.sku().currency(),
                        offer.sku().priceVersion(),
                        now
                );
            } else {
                repository.insertItem(
                        cart.cartId(),
                        skuId,
                        quantity,
                        offer.sku().priceMinor(),
                        offer.sku().currency(),
                        offer.sku().priceVersion(),
                        now
                );
            }

            repository.touchCart(cart.cartId(), now);
            return buildCartView(cart.cartId(), buyerId, nowInstant);
        });
    }

    @Override
    public CartView updateItemQuantity(String buyerId, String skuId, int quantity) {
        validateBuyerId(buyerId);
        validateSkuId(skuId);
        validateSingleInputQuantity(quantity, properties.getMaxItemQuantity());

        return transaction.execute(status -> {
            Optional<CartRow> cart = repository.findCartByBuyerIdForUpdate(buyerId);
            if (cart.isEmpty()) {
                throw new ResourceNotFoundException("Cart item not found");
            }
            CartItemRow existing = repository.findItem(cart.get().cartId(), skuId)
                    .orElseThrow(() -> new ResourceNotFoundException("Cart item not found"));
            if (quantity > existing.quantity()) {
                requireWithinDistinctSkuLimit(cart.get().cartId(), skuId, false);
            }

            Instant nowInstant = clock.instant();
            OffsetDateTime now = OffsetDateTime.ofInstant(nowInstant, ZoneOffset.UTC);

            repository.updateItemQuantity(cart.get().cartId(), skuId, quantity, now);
            repository.touchCart(cart.get().cartId(), now);
            return buildCartView(cart.get().cartId(), buyerId, nowInstant);
        });
    }

    @Override
    public CartView removeItem(String buyerId, String skuId) {
        validateBuyerId(buyerId);
        validateSkuId(skuId);

        return transaction.execute(status -> {
            Optional<CartRow> cart = repository.findCartByBuyerIdForUpdate(buyerId);
            if (cart.isEmpty()) {
                return emptyCart(null, buyerId, null);
            }

            Instant nowInstant = clock.instant();
            OffsetDateTime now = OffsetDateTime.ofInstant(nowInstant, ZoneOffset.UTC);

            int deleted = repository.deleteItem(cart.get().cartId(), skuId);
            Instant updatedAt = cart.get().updatedAt();
            if (deleted > 0) {
                repository.touchCart(cart.get().cartId(), now);
                updatedAt = nowInstant;
            }
            return buildCartView(cart.get().cartId(), buyerId, updatedAt);
        });
    }

    @Override
    public CartView clearCart(String buyerId) {
        validateBuyerId(buyerId);

        return transaction.execute(status -> {
            Optional<CartRow> cart = repository.findCartByBuyerIdForUpdate(buyerId);
            if (cart.isEmpty()) {
                return emptyCart(null, buyerId, null);
            }

            Instant nowInstant = clock.instant();
            OffsetDateTime now = OffsetDateTime.ofInstant(nowInstant, ZoneOffset.UTC);

            int deleted = repository.deleteAllItems(cart.get().cartId());
            Instant updatedAt = cart.get().updatedAt();
            if (deleted > 0) {
                repository.touchCart(cart.get().cartId(), now);
                updatedAt = nowInstant;
            }
            return emptyCart(cart.get().cartId(), buyerId, updatedAt);
        });
    }

    @Override
    public void deductItems(String buyerId, List<CartDeductionLine> lines) {
        validateBuyerId(buyerId);
        Objects.requireNonNull(lines, "lines must not be null");
        if (lines.isEmpty()) {
            return;
        }

        Set<String> seenSkus = new HashSet<>(lines.size());
        for (CartDeductionLine line : lines) {
            Objects.requireNonNull(line, "deduction line must not be null");
            validateSkuId(line.skuId());
            if (!seenSkus.add(line.skuId())) {
                throw new IllegalArgumentException("Duplicate SKU in deduction lines: " + line.skuId());
            }
        }

        transaction.executeWithoutResult(status -> {
            Optional<CartRow> cart = repository.findCartByBuyerIdForUpdate(buyerId);
            if (cart.isEmpty()) {
                return;
            }

            OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
            String cartId = cart.get().cartId();
            boolean changed = false;

            for (CartDeductionLine line : lines) {
                Optional<CartItemRow> existing = repository.findItem(cartId, line.skuId());
                if (existing.isEmpty()) {
                    continue;
                }
                int remaining = existing.get().quantity() - line.quantity();
                if (remaining <= 0) {
                    repository.deleteItem(cartId, line.skuId());
                } else {
                    repository.updateItemQuantity(cartId, line.skuId(), remaining, now);
                }
                changed = true;
            }

            if (changed) {
                repository.touchCart(cartId, now);
            }
        });
    }

    private CartRow ensureCartAndLock(String buyerId, OffsetDateTime now) {
        String candidateCartId = "crt_" + idGenerator.generate().toString().replace("-", "");
        repository.insertCartIfAbsent(candidateCartId, buyerId, now);
        return repository.findCartByBuyerIdForUpdate(buyerId)
                .orElseThrow(() -> new IllegalStateException("Cart row missing after insert for buyer"));
    }

    /**
     * Guards every quantity increase: a cart left above a lowered limit cannot grow at all, while a
     * cart exactly at the limit can still grow its existing lines.
     */
    private void requireWithinDistinctSkuLimit(String cartId, String skuId, boolean newLine) {
        int limit = properties.getMaxDistinctSkus();
        int distinctCount = repository.countItems(cartId);
        int attempted = newLine ? distinctCount + 1 : distinctCount;
        if (attempted > limit) {
            throw new CartLimitExceededException(
                    skuId,
                    CartLimitExceededException.LimitType.MAX_DISTINCT_SKUS,
                    limit,
                    attempted,
                    "Cart already has " + distinctCount + " distinct SKUs (limit " + limit + ")"
            );
        }
    }

    private CartView buildCartView(String cartId, String buyerId, Instant updatedAt) {
        List<CartItemRow> rows = repository.findItems(cartId);
        if (rows.isEmpty()) {
            return emptyCart(cartId, buyerId, updatedAt);
        }

        List<String> skuIds = rows.stream().map(CartItemRow::skuId).toList();
        Map<String, SkuOffer> offersBySku = catalog.findSkus(skuIds).stream()
                .collect(Collectors.toMap(o -> o.sku().skuId(), Function.identity()));

        List<CartItemView> items = new ArrayList<>(rows.size());
        int totalQuantity = 0;
        long totalAmountMinor = 0L;
        boolean hasWarnings = false;

        for (CartItemRow row : rows) {
            SkuOffer offer = offersBySku.get(row.skuId());
            boolean unavailable = (offer == null || !offer.available());

            long currentPriceMinor = offer != null ? offer.sku().priceMinor() : row.addedPriceMinor();
            long currentPriceVersion = offer != null ? offer.sku().priceVersion() : row.addedPriceVersion();
            String currency = offer != null ? offer.sku().currency() : row.addedCurrency();

            // Q20 / C9: price change is compared against the most recent add price; returning to the
            // same price clears the flag.
            boolean priceChanged = offer != null && currentPriceMinor != row.addedPriceMinor();

            int availableQty = inventory.findStock(row.skuId())
                    .map(StockLevel::availableQty)
                    .orElse(0);
            boolean outOfStock = availableQty == 0;
            boolean insufficientStock = availableQty < row.quantity();

            List<CartItemWarning> warnings = new ArrayList<>(3);
            if (priceChanged) {
                warnings.add(CartItemWarning.PRICE_CHANGED);
            }
            if (outOfStock) {
                warnings.add(CartItemWarning.OUT_OF_STOCK);
            } else if (insufficientStock) {
                warnings.add(CartItemWarning.INSUFFICIENT_STOCK);
            }
            if (unavailable) {
                warnings.add(CartItemWarning.ITEM_UNAVAILABLE);
            }

            if (!warnings.isEmpty()) {
                hasWarnings = true;
            }

            long lineTotalMinor = saturatedMultiply(currentPriceMinor, row.quantity());
            totalQuantity = Math.addExact(totalQuantity, row.quantity());
            totalAmountMinor = saturatedAdd(totalAmountMinor, lineTotalMinor);

            items.add(new CartItemView(
                    row.skuId(),
                    offer != null ? offer.productId() : null,
                    offer != null ? offer.productTitle() : null,
                    offer != null ? offer.sku().specName() : null,
                    offer != null ? offer.sku().sellerId() : null,
                    row.quantity(),
                    row.addedPriceMinor(),
                    currentPriceMinor,
                    currency,
                    row.addedPriceVersion(),
                    currentPriceVersion,
                    lineTotalMinor,
                    availableQty,
                    priceChanged,
                    outOfStock,
                    insufficientStock,
                    unavailable,
                    warnings
            ));
        }

        String cartCurrency = items.getFirst().currency();
        return new CartView(
                cartId,
                buyerId,
                cartCurrency,
                items,
                items.size(),
                totalQuantity,
                totalAmountMinor,
                hasWarnings,
                updatedAt
        );
    }

    private static CartView emptyCart(String cartId, String buyerId, Instant updatedAt) {
        return new CartView(cartId, buyerId, DEFAULT_CURRENCY, List.of(), 0, 0, 0L, false, updatedAt);
    }

    // Prices can rise after an add, so amounts saturate rather than throw: the buyer must always be
    // able to view and shrink the cart. Operands are never negative.
    private static long saturatedMultiply(long priceMinor, int quantity) {
        return priceMinor > Long.MAX_VALUE / quantity ? Long.MAX_VALUE : priceMinor * quantity;
    }

    private static long saturatedAdd(long left, long right) {
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    private static void validateBuyerId(String buyerId) {
        if (buyerId == null || buyerId.isBlank() || buyerId.length() > MAX_BUYER_ID_LENGTH) {
            throw new IllegalArgumentException("buyerId must be between 1 and " + MAX_BUYER_ID_LENGTH + " characters");
        }
    }

    static void validateSkuId(String skuId) {
        if (skuId == null || !SKU_ID.matcher(skuId).matches()) {
            throw new IllegalArgumentException("skuId must match " + SKU_ID.pattern());
        }
    }

    private static void validateSingleInputQuantity(int quantity, int maxItemQty) {
        if (quantity <= 0 || quantity > maxItemQty) {
            throw new IllegalArgumentException(
                    "quantity must be between 1 and " + maxItemQty + ", got: " + quantity
            );
        }
    }
}
