package io.github.joe830507.mercato.cart.internal;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for the {@code mercato_cart} schema. Callers own transactions, locking and time. */
@Repository
class CartRepository {

    record CartRow(String cartId, String buyerId, Instant createdAt, Instant updatedAt) {
    }

    record CartItemRow(
            String cartId,
            String skuId,
            int quantity,
            long addedPriceMinor,
            String addedCurrency,
            long addedPriceVersion,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    private final JdbcClient jdbc;

    CartRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void insertCartIfAbsent(String cartId, String buyerId, OffsetDateTime now) {
        jdbc.sql("""
                        INSERT INTO mercato_cart.carts (cart_id, buyer_id, created_at, updated_at)
                        VALUES (:cartId, :buyerId, :now, :now)
                        ON CONFLICT (buyer_id) DO NOTHING
                        """)
                .param("cartId", cartId)
                .param("buyerId", buyerId)
                .param("now", now)
                .update();
    }

    Optional<CartRow> findCartByBuyerId(String buyerId) {
        return jdbc.sql("""
                        SELECT cart_id, buyer_id, created_at, updated_at
                          FROM mercato_cart.carts
                         WHERE buyer_id = :buyerId
                        """)
                .param("buyerId", buyerId)
                .query(this::mapCartRow)
                .optional();
    }

    Optional<CartRow> findCartByBuyerIdForUpdate(String buyerId) {
        return jdbc.sql("""
                        SELECT cart_id, buyer_id, created_at, updated_at
                          FROM mercato_cart.carts
                         WHERE buyer_id = :buyerId
                           FOR UPDATE
                        """)
                .param("buyerId", buyerId)
                .query(this::mapCartRow)
                .optional();
    }

    void touchCart(String cartId, OffsetDateTime now) {
        jdbc.sql("""
                        UPDATE mercato_cart.carts
                           SET updated_at = :now
                         WHERE cart_id = :cartId
                        """)
                .param("now", now)
                .param("cartId", cartId)
                .update();
    }

    List<CartItemRow> findItems(String cartId) {
        return jdbc.sql("""
                        SELECT cart_id, sku_id, quantity, added_price_minor, added_currency,
                               added_price_version, created_at, updated_at
                          FROM mercato_cart.cart_items
                         WHERE cart_id = :cartId
                         ORDER BY created_at ASC, sku_id ASC
                        """)
                .param("cartId", cartId)
                .query(this::mapCartItemRow)
                .list();
    }

    Optional<CartItemRow> findItem(String cartId, String skuId) {
        return jdbc.sql("""
                        SELECT cart_id, sku_id, quantity, added_price_minor, added_currency,
                               added_price_version, created_at, updated_at
                          FROM mercato_cart.cart_items
                         WHERE cart_id = :cartId
                           AND sku_id = :skuId
                        """)
                .param("cartId", cartId)
                .param("skuId", skuId)
                .query(this::mapCartItemRow)
                .optional();
    }

    int countItems(String cartId) {
        return jdbc.sql("""
                        SELECT COUNT(*)
                          FROM mercato_cart.cart_items
                         WHERE cart_id = :cartId
                        """)
                .param("cartId", cartId)
                .query(Integer.class)
                .single();
    }

    void insertItem(
            String cartId,
            String skuId,
            int quantity,
            long addedPriceMinor,
            String addedCurrency,
            long addedPriceVersion,
            OffsetDateTime now
    ) {
        jdbc.sql("""
                        INSERT INTO mercato_cart.cart_items
                            (cart_id, sku_id, quantity, added_price_minor, added_currency,
                             added_price_version, created_at, updated_at)
                        VALUES
                            (:cartId, :skuId, :quantity, :addedPriceMinor, :addedCurrency,
                             :addedPriceVersion, :now, :now)
                        """)
                .param("cartId", cartId)
                .param("skuId", skuId)
                .param("quantity", quantity)
                .param("addedPriceMinor", addedPriceMinor)
                .param("addedCurrency", addedCurrency)
                .param("addedPriceVersion", addedPriceVersion)
                .param("now", now)
                .update();
    }

    void updateItemOnAdd(
            String cartId,
            String skuId,
            int newQuantity,
            long addedPriceMinor,
            String addedCurrency,
            long addedPriceVersion,
            OffsetDateTime now
    ) {
        jdbc.sql("""
                        UPDATE mercato_cart.cart_items
                           SET quantity = :quantity,
                               added_price_minor = :addedPriceMinor,
                               added_currency = :addedCurrency,
                               added_price_version = :addedPriceVersion,
                               updated_at = :now
                         WHERE cart_id = :cartId
                           AND sku_id = :skuId
                        """)
                .param("quantity", newQuantity)
                .param("addedPriceMinor", addedPriceMinor)
                .param("addedCurrency", addedCurrency)
                .param("addedPriceVersion", addedPriceVersion)
                .param("now", now)
                .param("cartId", cartId)
                .param("skuId", skuId)
                .update();
    }

    int updateItemQuantity(String cartId, String skuId, int quantity, OffsetDateTime now) {
        return jdbc.sql("""
                        UPDATE mercato_cart.cart_items
                           SET quantity = :quantity,
                               updated_at = :now
                         WHERE cart_id = :cartId
                           AND sku_id = :skuId
                        """)
                .param("quantity", quantity)
                .param("now", now)
                .param("cartId", cartId)
                .param("skuId", skuId)
                .update();
    }

    int deleteItem(String cartId, String skuId) {
        return jdbc.sql("""
                        DELETE FROM mercato_cart.cart_items
                         WHERE cart_id = :cartId
                           AND sku_id = :skuId
                        """)
                .param("cartId", cartId)
                .param("skuId", skuId)
                .update();
    }

    int deleteAllItems(String cartId) {
        return jdbc.sql("""
                        DELETE FROM mercato_cart.cart_items
                         WHERE cart_id = :cartId
                        """)
                .param("cartId", cartId)
                .update();
    }

    private CartRow mapCartRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new CartRow(
                rs.getString("cart_id"),
                rs.getString("buyer_id"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant()
        );
    }

    private CartItemRow mapCartItemRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new CartItemRow(
                rs.getString("cart_id"),
                rs.getString("sku_id"),
                rs.getInt("quantity"),
                rs.getLong("added_price_minor"),
                rs.getString("added_currency"),
                rs.getLong("added_price_version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant()
        );
    }
}
