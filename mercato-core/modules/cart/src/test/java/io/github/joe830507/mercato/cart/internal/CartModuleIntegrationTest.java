package io.github.joe830507.mercato.cart.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.cart.api.CartDeductionLine;
import io.github.joe830507.mercato.cart.api.CartItemView;
import io.github.joe830507.mercato.cart.api.CartLimitExceededException;
import io.github.joe830507.mercato.cart.api.CartView;
import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuOffer;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.iam.api.ResourceNotFoundException;
import io.github.joe830507.mercato.inventory.api.AdjustmentOutcome;
import io.github.joe830507.mercato.inventory.api.CommandResult;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Module-level PostgreSQL integration tests for {@link CartService} covering concurrency (C2, C4,
 * C5, C7), limit lowering (C7), N4/K19 deduction semantics, and injectable {@link Clock} usage.
 */
class CartModuleIntegrationTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-28T10:00:00Z");
    private static final String SELLER_ID = "sel_self_operated";

    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();
    private static final HikariDataSource DATA_SOURCE = new HikariDataSource();

    static {
        POSTGRES.start();
        DATA_SOURCE.setJdbcUrl(POSTGRES.getJdbcUrl());
        DATA_SOURCE.setUsername(POSTGRES.getUsername());
        DATA_SOURCE.setPassword(POSTGRES.getPassword());
        DATA_SOURCE.setMaximumPoolSize(32);
        Flyway.configure()
                .dataSource(DATA_SOURCE)
                .schemas("mercato_cart")
                .locations("classpath:db/migration/cart")
                .load()
                .migrate();
    }

    private static final JdbcTransactionManager TRANSACTIONS = new JdbcTransactionManager(DATA_SOURCE);
    private static final JdbcClient JDBC = JdbcClient.create(DATA_SOURCE);

    private StubCatalog catalog;
    private StubInventory inventory;
    private CartProperties properties;
    private CartService cartService;

    @BeforeEach
    void setUp() {
        catalog = new StubCatalog();
        inventory = new StubInventory();
        properties = new CartProperties();
        cartService = new CartService(
                new CartRepository(JDBC),
                catalog,
                inventory,
                properties,
                TRANSACTIONS,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC)
        );
    }

    @Test
    void c2_twentyConcurrentFirstTimeAddsCreateExactlyOneCart() throws Exception {
        String buyerId = newId("buyer");
        String skuId = registerActiveSku("sku_c2", 10_000L, 100);

        List<Callable<CartView>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tasks.add(() -> cartService.addItem(buyerId, skuId, 1));
        }

        List<CartView> results = runTogether(tasks);
        assertThat(results).hasSize(20);

        int cartRowCount = JDBC.sql("SELECT COUNT(*) FROM mercato_cart.carts WHERE buyer_id = ?")
                .param(buyerId)
                .query(Integer.class)
                .single();
        assertThat(cartRowCount).isEqualTo(1);

        CartView finalCart = cartService.getCart(buyerId);
        assertThat(finalCart.items()).hasSize(1);
        assertThat(finalCart.items().getFirst().quantity()).isEqualTo(20);
        assertThat(finalCart.updatedAt()).isEqualTo(FIXED_NOW);
    }

    @Test
    void c4_fiftyConcurrentAddsSameSkuAndFiftyDistinctSkus() throws Exception {
        String buyerSameSku = newId("buyer_same");
        String sharedSku = registerActiveSku("sku_c4_shared", 20_000L, 200);

        List<Callable<CartView>> sameSkuTasks = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            sameSkuTasks.add(() -> cartService.addItem(buyerSameSku, sharedSku, 1));
        }
        runTogether(sameSkuTasks);

        CartView sameCart = cartService.getCart(buyerSameSku);
        assertThat(sameCart.itemCount()).isEqualTo(1);
        assertThat(sameCart.items().getFirst().quantity()).isEqualTo(50);

        String buyerDistinct = newId("buyer_distinct");
        List<Callable<CartView>> distinctTasks = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            String sku = registerActiveSku("sku_c4_" + i, 15_000L, 50);
            distinctTasks.add(() -> cartService.addItem(buyerDistinct, sku, 1));
        }
        runTogether(distinctTasks);

        CartView distinctCart = cartService.getCart(buyerDistinct);
        assertThat(distinctCart.itemCount()).isEqualTo(50);
        assertThat(distinctCart.totalQuantity()).isEqualTo(50);
    }

    @Test
    void c5_concurrentUpdateAddAndRemoveProduceLinearizableResults() throws Exception {
        // 1. update(10) vs add(3) starting from qty 5 -> either 10 (add then update) or 13 (update then add)
        for (int round = 0; round < 10; round++) {
            String buyer = newId("buyer_c5_ua");
            String sku = registerActiveSku("sku_c5_ua_" + round, 10_000L, 50);
            cartService.addItem(buyer, sku, 5);

            runTogether(List.of(
                    () -> cartService.updateItemQuantity(buyer, sku, 10),
                    () -> cartService.addItem(buyer, sku, 3)
            ));

            int finalQty = cartService.getCart(buyer).items().getFirst().quantity();
            assertThat(finalQty).isIn(10, 13);
        }

        // 2. remove vs add(4) starting from qty 5 -> either absent (add then remove) or 4 (remove then add)
        for (int round = 0; round < 10; round++) {
            String buyer = newId("buyer_c5_ra");
            String sku = registerActiveSku("sku_c5_ra_" + round, 10_000L, 50);
            cartService.addItem(buyer, sku, 5);

            runTogether(List.of(
                    () -> cartService.removeItem(buyer, sku),
                    () -> cartService.addItem(buyer, sku, 4)
            ));

            List<CartItemView> items = cartService.getCart(buyer).items();
            if (!items.isEmpty()) {
                assertThat(items).hasSize(1);
                assertThat(items.getFirst().quantity()).isEqualTo(4);
            }
        }

        // 3. update(7) vs update(12) -> last commit wins (either 7 or 12, never anything else)
        for (int round = 0; round < 10; round++) {
            String buyer = newId("buyer_c5_uu");
            String sku = registerActiveSku("sku_c5_uu_" + round, 10_000L, 50);
            cartService.addItem(buyer, sku, 1);

            runTogether(List.of(
                    () -> cartService.updateItemQuantity(buyer, sku, 7),
                    () -> cartService.updateItemQuantity(buyer, sku, 12)
            ));

            int finalQty = cartService.getCart(buyer).items().getFirst().quantity();
            assertThat(finalQty).isIn(7, 12);
        }
    }

    @Test
    void c7_concurrentRaceFor50thSlotAllowsExactlyOneAndLoweringLimitsPreservesExistingCart() throws Exception {
        String buyer = newId("buyer_c7");
        for (int i = 0; i < 49; i++) {
            String sku = registerActiveSku("sku_c7_fill_" + i, 5_000L, 20);
            cartService.addItem(buyer, sku, 1);
        }

        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger limitExceeded = new AtomicInteger();
        List<Callable<Void>> racers = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            String contenderSku = registerActiveSku("sku_c7_race_" + i, 5_000L, 20);
            racers.add(() -> {
                try {
                    cartService.addItem(buyer, contenderSku, 1);
                    succeeded.incrementAndGet();
                } catch (CartLimitExceededException ex) {
                    assertThat(ex.getLimitType()).isEqualTo(CartLimitExceededException.LimitType.MAX_DISTINCT_SKUS);
                    limitExceeded.incrementAndGet();
                }
                return null;
            });
        }

        runTogether(racers);
        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(limitExceeded.get()).isEqualTo(9);
        assertThat(cartService.getCart(buyer).itemCount()).isEqualTo(50);

        // Lower limits below existing cart contents
        String existingSku = cartService.getCart(buyer).items().getFirst().skuId();
        cartService.updateItemQuantity(buyer, existingSku, 40);

        properties.setMaxItemQuantity(20);
        properties.setMaxDistinctSkus(10);

        // Viewing still works and preserves existing items
        CartView viewed = cartService.getCart(buyer);
        assertThat(viewed.itemCount()).isEqualTo(50);
        assertThat(viewed.items().stream().filter(i -> i.skuId().equals(existingSku)).findFirst().orElseThrow().quantity())
                .isEqualTo(40);

        // Adding to existing SKU above new limit -> 409 CART_LIMIT_EXCEEDED
        assertThatThrownBy(() -> cartService.addItem(buyer, existingSku, 1))
                .isInstanceOf(CartLimitExceededException.class);

        // Adding a new SKU when distinct count exceeds new limit -> 409 CART_LIMIT_EXCEEDED
        String extraSku = registerActiveSku("sku_c7_extra", 5_000L, 20);
        assertThatThrownBy(() -> cartService.addItem(buyer, extraSku, 1))
                .isInstanceOf(CartLimitExceededException.class);

        // Reducing quantity to within new limit succeeds
        CartView reduced = cartService.updateItemQuantity(buyer, existingSku, 15);
        assertThat(reduced.items().stream().filter(i -> i.skuId().equals(existingSku)).findFirst().orElseThrow().quantity())
                .isEqualTo(15);

        // Setting quantity above new limit -> 400 IllegalArgumentException
        assertThatThrownBy(() -> cartService.updateItemQuantity(buyer, existingSku, 25))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void n4_k19_deductItemsDeductsByQuantityClampedAtZeroAndPreservesOtherItems() {
        String buyer = newId("buyer_n4");
        String skuAddedMore = registerActiveSku("sku_n4_more", 10_000L, 50);
        String skuUntouched = registerActiveSku("sku_n4_untouched", 20_000L, 50);
        String skuReducedBeforeDeduct = registerActiveSku("sku_n4_reduced", 30_000L, 50);
        String skuRemovedBeforeDeduct = registerActiveSku("sku_n4_removed", 40_000L, 50);
        String skuReaddedBeforeDeduct = registerActiveSku("sku_n4_readded", 50_000L, 50);

        // Initial checkout was for qty=2 of each (except skuUntouched)
        cartService.addItem(buyer, skuAddedMore, 5); // 2 + 3 added before deduct -> expect 3
        cartService.addItem(buyer, skuUntouched, 4); // not checked out -> expect 4
        cartService.addItem(buyer, skuReducedBeforeDeduct, 1); // reduced to 1 before deduct 2 -> clamped to 0 (removed)
        // skuRemovedBeforeDeduct not in cart -> no-op
        cartService.addItem(buyer, skuReaddedBeforeDeduct, 3); // removed then re-added 3 before deduct 2 -> expect 1

        cartService.deductItems(buyer, List.of(
                new CartDeductionLine(skuAddedMore, 2),
                new CartDeductionLine(skuReducedBeforeDeduct, 2),
                new CartDeductionLine(skuRemovedBeforeDeduct, 2),
                new CartDeductionLine(skuReaddedBeforeDeduct, 2)
        ));

        CartView after = cartService.getCart(buyer);
        Map<String, Integer> qtyBySku = after.items().stream()
                .collect(java.util.stream.Collectors.toMap(CartItemView::skuId, CartItemView::quantity));

        assertThat(qtyBySku).containsOnly(
                Map.entry(skuAddedMore, 3),
                Map.entry(skuUntouched, 4),
                Map.entry(skuReaddedBeforeDeduct, 1)
        );

        // Duplicate SKU in deduction lines is rejected
        assertThatThrownBy(() -> cartService.deductItems(buyer, List.of(
                new CartDeductionLine(skuAddedMore, 1),
                new CartDeductionLine(skuAddedMore, 1)
        ))).isInstanceOf(IllegalArgumentException.class);

        // Updating non-existent item throws ResourceNotFoundException
        assertThatThrownBy(() -> cartService.updateItemQuantity(buyer, skuRemovedBeforeDeduct, 1))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void deductItemsRollsBackWithCallerTransaction() {
        String buyer = newId("buyer_rollback");
        String partial = registerActiveSku("sku_rb_partial", 10_000L, 50);
        String full = registerActiveSku("sku_rb_full", 10_000L, 50);
        cartService.addItem(buyer, partial, 5);
        cartService.addItem(buyer, full, 2);

        assertThatThrownBy(() -> new TransactionTemplate(TRANSACTIONS).executeWithoutResult(status -> {
            cartService.deductItems(buyer, List.of(
                    new CartDeductionLine(partial, 3),
                    new CartDeductionLine(full, 2)
            ));
            // The deduction is visible inside the caller's transaction before it fails
            assertThat(quantities(cartService.getCart(buyer))).containsOnly(Map.entry(partial, 2));
            throw new IllegalStateException("caller failed");
        })).isInstanceOf(IllegalStateException.class).hasMessage("caller failed");

        assertThat(quantities(cartService.getCart(buyer)))
                .containsOnly(Map.entry(partial, 5), Map.entry(full, 2));
    }

    @Test
    void cartAboveLoweredSkuLimitCannotGrowButCanShrink() {
        String buyer = newId("buyer_above");
        String first = registerActiveSku("sku_above_1", 10_000L, 50);
        String second = registerActiveSku("sku_above_2", 10_000L, 50);
        String third = registerActiveSku("sku_above_3", 10_000L, 50);
        for (String sku : List.of(first, second, third)) {
            cartService.addItem(buyer, sku, 5);
        }
        properties.setMaxDistinctSkus(2);
        CartView before = cartService.getCart(buyer);

        String extra = registerActiveSku("sku_above_extra", 10_000L, 50);
        assertSkuLimitExceeded(() -> cartService.addItem(buyer, first, 1));
        assertSkuLimitExceeded(() -> cartService.addItem(buyer, extra, 1));
        assertSkuLimitExceeded(() -> cartService.updateItemQuantity(buyer, first, 6));
        assertThat(cartService.getCart(buyer)).isEqualTo(before);

        // Unchanged and lower quantities are not increases
        cartService.updateItemQuantity(buyer, first, 5);
        assertThat(quantities(cartService.updateItemQuantity(buyer, first, 4))).containsEntry(first, 4);
        assertThat(quantities(cartService.removeItem(buyer, third))).containsOnlyKeys(first, second);
    }

    @Test
    void cartExactlyAtLoweredSkuLimitCanGrowExistingLinesOnly() {
        String buyer = newId("buyer_at");
        String first = registerActiveSku("sku_at_1", 10_000L, 50);
        String second = registerActiveSku("sku_at_2", 10_000L, 50);
        cartService.addItem(buyer, first, 5);
        cartService.addItem(buyer, second, 5);
        properties.setMaxDistinctSkus(2);

        cartService.addItem(buyer, first, 1);
        cartService.updateItemQuantity(buyer, second, 9);
        String extra = registerActiveSku("sku_at_extra", 10_000L, 50);
        assertSkuLimitExceeded(() -> cartService.addItem(buyer, extra, 1));

        assertThat(quantities(cartService.getCart(buyer)))
                .containsOnly(Map.entry(first, 6), Map.entry(second, 9));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "sku\u0000bad", "sku/bad", "sku bad", "sku_bad\n",
            "a2345678901234567890123456789012345678901234567890123456789012345"})
    void malformedSkuIdIsRejectedByEveryModuleOperation(String skuId) {
        String buyer = newId("buyer_bad_sku");
        assertThatThrownBy(() -> cartService.addItem(buyer, skuId, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cartService.updateItemQuantity(buyer, skuId, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cartService.removeItem(buyer, skuId))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cartService.deductItems(buyer, List.of(new CartDeductionLine(skuId, 1))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertSkuLimitExceeded(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(CartLimitExceededException.class, ex ->
                assertThat(ex.getLimitType()).isEqualTo(CartLimitExceededException.LimitType.MAX_DISTINCT_SKUS));
    }

    private static Map<String, Integer> quantities(CartView cart) {
        return cart.items().stream()
                .collect(java.util.stream.Collectors.toMap(CartItemView::skuId, CartItemView::quantity));
    }

    private String registerActiveSku(String prefix, long priceMinor, int availableQty) {
        String skuId = newId(prefix);
        catalog.put(new SkuOffer(
                new SkuSnapshot(skuId, SELLER_ID, "Standard", SkuStatus.ACTIVE, priceMinor, "TWD", 1L),
                "prd_" + skuId,
                "Product " + skuId,
                ProductStatus.ACTIVE
        ));
        inventory.put(skuId, availableQty);
        return skuId;
    }

    private static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().substring(0, 12);
    }

    private static <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(tasks.size());
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(executor.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private static final class StubCatalog implements CatalogModuleApi {
        private final Map<String, SkuOffer> offers = new ConcurrentHashMap<>();

        void put(SkuOffer offer) {
            offers.put(offer.sku().skuId(), offer);
        }

        @Override
        public List<SkuOffer> findSkus(Collection<String> skuIds) {
            return skuIds.stream()
                    .map(offers::get)
                    .filter(java.util.Objects::nonNull)
                    .toList();
        }

        @Override public Category createCategory(NewCategory category) { throw new UnsupportedOperationException(); }
        @Override public List<Category> listCategories() { throw new UnsupportedOperationException(); }
        @Override public ProductSnapshot createProduct(NewProduct product) { throw new UnsupportedOperationException(); }
        @Override public ProductSnapshot updateProduct(String productId, String categoryId, String title, String description) { throw new UnsupportedOperationException(); }
        @Override public ProductSnapshot addSku(String productId, NewSku sku) { throw new UnsupportedOperationException(); }
        @Override public ProductSnapshot renameSku(String skuId, String specName) { throw new UnsupportedOperationException(); }
        @Override public ProductSnapshot changePrice(String skuId, Money price) { throw new UnsupportedOperationException(); }
        @Override public ProductSnapshot changeStatus(String productId, ProductStatus status) { throw new UnsupportedOperationException(); }
        @Override public ProductSnapshot changeSkuStatus(String skuId, SkuStatus status) { throw new UnsupportedOperationException(); }
        @Override public List<ProductSnapshot> findProducts(Collection<String> productIds) { throw new UnsupportedOperationException(); }
        @Override public List<String> listProductIds(String afterProductId, int limit) { throw new UnsupportedOperationException(); }
    }

    private static final class StubInventory implements InventoryModuleApi {
        private final Map<String, StockLevel> levels = new ConcurrentHashMap<>();

        void put(String skuId, int availableQty) {
            levels.put(skuId, new StockLevel(skuId, SELLER_ID, availableQty, 0));
        }

        @Override
        public Optional<StockLevel> findStock(String skuId) {
            return Optional.ofNullable(levels.get(skuId));
        }

        @Override public ReserveResult reserve(String checkoutId, List<ReservationLine> lines) { throw new UnsupportedOperationException(); }
        @Override public CommandResult commit(String checkoutId) { throw new UnsupportedOperationException(); }
        @Override public CommandResult release(String checkoutId) { throw new UnsupportedOperationException(); }
        @Override public CommandResult cancelRestock(String checkoutId) { throw new UnsupportedOperationException(); }
        @Override public CommandResult reacquire(String checkoutId) { throw new UnsupportedOperationException(); }
        @Override public AdjustmentOutcome adjustStock(StockAdjustment adjustment) { throw new UnsupportedOperationException(); }
        @Override public Optional<ReservationStatus> findReservationStatus(String checkoutId) { throw new UnsupportedOperationException(); }
    }
}
