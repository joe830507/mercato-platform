package io.github.joe830507.mercato.cart.internal;

import static io.github.joe830507.mercato.cart.internal.jooq.Tables.CARTS;
import static io.github.joe830507.mercato.cart.internal.jooq.Tables.CART_ITEMS;
import static org.jooq.impl.DSL.excluded;
import static org.jooq.impl.DSL.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Records;
import org.springframework.stereotype.Repository;

/** SQL for the {@code mercato_cart} schema. Callers own transactions, locking order and time. */
@Repository
class CartRepository {

    /** One SKU in a cart. */
    record Line(String skuId, int quantity, long addedPriceMinor, String addedCurrency, long addedPriceVersion) {
    }

    private final DSLContext dsl;

    CartRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** Bounds every statement of the surrounding transaction, until it ends. */
    void limitReads() {
        dsl.fetch("SELECT set_config('statement_timeout', '5s', true)");
    }

    /** Bounds every wait of the surrounding transaction, until it ends: one lock, one statement, and all of it. */
    void limitWrites() {
        dsl.fetch("""
                SELECT set_config('lock_timeout', '3s', true),
                       set_config('statement_timeout', '5s', true),
                       set_config('transaction_timeout', '10s', true)
                """);
    }

    /**
     * Waits for a transaction that is creating the same buyer's cart, and then leaves that cart alone. Locking
     * is a statement of its own, because only a new statement sees a row that was committed meanwhile.
     */
    void createCartIfAbsent(String cartId, String buyerId, Instant now) {
        dsl.insertInto(CARTS)
                .set(CARTS.CART_ID, cartId)
                .set(CARTS.BUYER_ID, buyerId)
                .set(CARTS.CREATED_AT, now)
                .set(CARTS.UPDATED_AT, now)
                .onConflict(CARTS.BUYER_ID)
                .doNothing()
                .execute();
    }

    /** Locks the buyer's cart until the transaction ends. Every write of a cart takes this lock first. */
    Optional<String> lockCart(String buyerId) {
        return dsl.select(CARTS.CART_ID)
                .from(CARTS)
                .where(CARTS.BUYER_ID.eq(buyerId))
                .forUpdate()
                .fetchOptional(CARTS.CART_ID);
    }

    /** Newest first; empty without a cart. */
    List<Line> lines(String buyerId) {
        return dsl.select(CART_ITEMS.SKU_ID, CART_ITEMS.QUANTITY, CART_ITEMS.ADDED_PRICE_MINOR,
                        CART_ITEMS.ADDED_CURRENCY, CART_ITEMS.ADDED_PRICE_VERSION)
                .from(CART_ITEMS)
                .join(CARTS).on(CARTS.CART_ID.eq(CART_ITEMS.CART_ID))
                .where(CARTS.BUYER_ID.eq(buyerId))
                .orderBy(CART_ITEMS.CREATED_AT.desc(), CART_ITEMS.SKU_ID)
                .fetch(Records.mapping(Line::new));
    }

    /**
     * Inserts the SKU or adds to its quantity. The base price only moves forward: a request that read an older
     * price version and writes last leaves it as it is.
     */
    void add(String cartId, Line added, Instant now) {
        Condition notOlder = excluded(CART_ITEMS.ADDED_PRICE_VERSION).ge(CART_ITEMS.ADDED_PRICE_VERSION);
        dsl.insertInto(CART_ITEMS)
                .set(CART_ITEMS.CART_ID, cartId)
                .set(CART_ITEMS.SKU_ID, added.skuId())
                .set(CART_ITEMS.QUANTITY, added.quantity())
                .set(CART_ITEMS.ADDED_PRICE_MINOR, added.addedPriceMinor())
                .set(CART_ITEMS.ADDED_CURRENCY, added.addedCurrency())
                .set(CART_ITEMS.ADDED_PRICE_VERSION, added.addedPriceVersion())
                .set(CART_ITEMS.CREATED_AT, now)
                .set(CART_ITEMS.UPDATED_AT, now)
                .onConflict(CART_ITEMS.CART_ID, CART_ITEMS.SKU_ID)
                .doUpdate()
                .set(CART_ITEMS.QUANTITY, CART_ITEMS.QUANTITY.plus(added.quantity()))
                .set(CART_ITEMS.ADDED_PRICE_MINOR, when(notOlder, excluded(CART_ITEMS.ADDED_PRICE_MINOR))
                        .otherwise(CART_ITEMS.ADDED_PRICE_MINOR))
                .set(CART_ITEMS.ADDED_CURRENCY, when(notOlder, excluded(CART_ITEMS.ADDED_CURRENCY))
                        .otherwise(CART_ITEMS.ADDED_CURRENCY))
                .set(CART_ITEMS.ADDED_PRICE_VERSION, when(notOlder, excluded(CART_ITEMS.ADDED_PRICE_VERSION))
                        .otherwise(CART_ITEMS.ADDED_PRICE_VERSION))
                .set(CART_ITEMS.UPDATED_AT, now)
                .execute();
        touch(cartId, now);
    }

    void setQuantity(String cartId, String skuId, int quantity, Instant now) {
        dsl.update(CART_ITEMS)
                .set(CART_ITEMS.QUANTITY, quantity)
                .set(CART_ITEMS.UPDATED_AT, now)
                .where(CART_ITEMS.CART_ID.eq(cartId))
                .and(CART_ITEMS.SKU_ID.eq(skuId))
                .execute();
        touch(cartId, now);
    }

    void remove(String cartId, String skuId, Instant now) {
        if (dsl.deleteFrom(CART_ITEMS)
                .where(CART_ITEMS.CART_ID.eq(cartId))
                .and(CART_ITEMS.SKU_ID.eq(skuId))
                .execute() > 0) {
            touch(cartId, now);
        }
    }

    void clear(String cartId, Instant now) {
        if (dsl.deleteFrom(CART_ITEMS).where(CART_ITEMS.CART_ID.eq(cartId)).execute() > 0) {
            touch(cartId, now);
        }
    }

    /**
     * Takes {@code quantity} pieces of one SKU out of the cart and removes the SKU when none would be left. The
     * base price stays.
     *
     * @return whether the cart had the SKU
     */
    boolean deduct(String cartId, String skuId, int quantity, Instant now) {
        Condition sameLine = CART_ITEMS.CART_ID.eq(cartId).and(CART_ITEMS.SKU_ID.eq(skuId));
        boolean changed = dsl.deleteFrom(CART_ITEMS)
                .where(sameLine)
                .and(CART_ITEMS.QUANTITY.le(quantity))
                .execute() > 0
                || dsl.update(CART_ITEMS)
                        .set(CART_ITEMS.QUANTITY, CART_ITEMS.QUANTITY.minus(quantity))
                        .set(CART_ITEMS.UPDATED_AT, now)
                        .where(sameLine)
                        .execute() > 0;
        if (changed) {
            touch(cartId, now);
        }
        return changed;
    }

    private void touch(String cartId, Instant now) {
        dsl.update(CARTS).set(CARTS.UPDATED_AT, now).where(CARTS.CART_ID.eq(cartId)).execute();
    }
}
