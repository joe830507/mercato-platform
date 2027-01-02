package io.github.joe830507.mercato.ordering.internal;

import static io.github.joe830507.mercato.ordering.internal.CheckoutResult.*;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.SkuOffer;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.ordering.internal.CheckoutStore.Line;
import io.github.joe830507.mercato.ordering.internal.CheckoutStore.LostLease;
import io.github.joe830507.mercato.ordering.internal.CheckoutStore.Request;
import io.github.joe830507.mercato.ordering.internal.CheckoutStore.Session;
import io.github.joe830507.mercato.ordering.internal.CheckoutStore.UnknownCommit;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
class CheckoutService {
    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);
    private final CheckoutStore store;
    private final CheckoutOrderWriter writer;
    private final CatalogModuleApi catalog;
    private final InventoryModuleApi inventory;
    private final CheckoutRateLimiter limiter;
    private final CheckoutPolicy policy;
    private final Clock clock;
    private final OrderingMetrics metrics;
    private final Semaphore waiters;

    CheckoutService(CheckoutStore store, CheckoutOrderWriter writer, CatalogModuleApi catalog,
                    InventoryModuleApi inventory, CheckoutRateLimiter limiter, CheckoutPolicy policy,
                    Clock clock, OrderingMetrics metrics) {
        this.store = store;
        this.writer = writer;
        this.catalog = catalog;
        this.inventory = inventory;
        this.limiter = limiter;
        this.policy = policy;
        this.clock = clock;
        this.metrics = metrics;
        waiters = new Semaphore(policy.maxWaiters());
    }

    CheckoutResult checkout(CheckoutInput input, String correlation) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Checkout requires independent transactions");
        }
        CheckoutResult result;
        try {
            result = dispatch(input, correlation);
        } catch (RuntimeException failure) {
            result = classify(failure, null, null);
        }
        metrics.checkout(result.metric());
        return result;
    }

    private CheckoutResult dispatch(CheckoutInput input, String correlation) {
        String hash = input.hash();
        Request request = store.find(input);
        if (request == null) {
            if (!limiter.allow(input.buyer(), input.key())) {
                return LIMITED;
            }
            UUID token = UUID.randomUUID();
            try {
                request = store.bind(input, hash, token);
            } catch (UnknownCommit unknown) {
                request = store.resolveClaim(input, token);
            }
            if (request == null) {
                request = store.find(input);
            } else if (token.equals(request.token())) {
                return execute(request, input, correlation);
            }
        }
        if (!request.hash().equals(hash)) {
            return CONFLICT;
        }
        if (request.result() != null) {
            return request.result();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Request acquired = null;
        boolean waiting = false;
        try {
            while (request.result() == null) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return BUSY;
                }
                if (!waiting) {
                    waiting = waiters.tryAcquire();
                    if (!waiting) {
                        return BUSY;
                    }
                }
                if (request.available(clock.instant())) {
                    UUID token = UUID.randomUUID();
                    try {
                        try {
                            request = store.take(request.id(), token, TimeUnit.NANOSECONDS.toMillis(remaining));
                        } catch (UnknownCommit unknown) {
                            request = store.resolveClaim(input, token);
                        }
                        if (token.equals(request.token())) {
                            acquired = request;
                            break;
                        }
                        if (request.result() != null) {
                            return request.result();
                        }
                    } catch (RuntimeException failure) {
                        if (!lockTimeout(failure)) {
                            throw failure;
                        }
                    }
                }
                TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(200), deadline - System.nanoTime()));
                request = store.find(input);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return BUSY;
        } catch (RuntimeException failure) {
            return classify(failure, request.id(), request.checkoutId());
        } finally {
            if (waiting) {
                waiters.release();
            }
        }
        return acquired == null ? request.result() : execute(acquired, input, correlation);
    }

    private static boolean lockTimeout(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private CheckoutResult execute(Request lease, CheckoutInput input, String correlation) {
        try {
            return process(lease, input, correlation);
        } catch (LostLease lost) {
            metrics.compensation("lease_lost");
            return dispatch(input, correlation);
        }
    }

    private CheckoutResult process(Request lease, CheckoutInput input, String correlation) {
        boolean retryClosed = true;
        Session session = null;
        String activeCheckoutId = lease.checkoutId();
        if (activeCheckoutId != null) {
            try {
                session = store.resume(lease);
                activeCheckoutId = session.id();
            } catch (LostLease lost) {
                throw lost;
            } catch (RuntimeException failure) {
                return compensate(lease, activeCheckoutId, classify(failure, lease.id(), activeCheckoutId), false);
            }
            if (!clock.instant().isBefore(session.created().plus(policy.resumeWindow()))) {
                CheckoutResult result = compensate(lease, activeCheckoutId, null, true);
                if (result != null) {
                    return result;
                }
                metrics.takeover("restarted");
                session = null;
                activeCheckoutId = null;
            } else {
                metrics.takeover("resumed");
            }
        }
        while (true) {
            CheckoutResult failure;
            boolean restart = false;
            try {
                if (session == null) {
                    List<Line> lines = new ArrayList<>();
                    CheckoutResult rejected = check(input, lines);
                    if (rejected != null) {
                        return store.reject(lease, rejected);
                    }
                    session = store.open(lease, lines);
                    activeCheckoutId = session.id();
                }
                ReserveResult reservation = reserve(session);
                switch (reservation.outcome()) {
                    case RESERVED, ALREADY_RESERVED -> {
                        return store.create(lease, session, input, correlation, writer);
                    }
                    case OUT_OF_STOCK -> failure = rejected("OUT_OF_STOCK", session.lines().stream()
                            .filter(line -> reservation.unavailableSkuIds().contains(line.skuId()))
                            .map(line -> Map.of("skuId", line.skuId(), "requestedQty", line.quantity())).toList());
                    case CHECKOUT_CLOSED -> {
                        restart = retryClosed;
                        retryClosed = false;
                        if (restart) {
                            failure = null;
                        } else {
                            log.error("Checkout failed reason=CHECKOUT_CLOSED_EXHAUSTED request_id={} checkout_id={}",
                                    lease.id(), activeCheckoutId);
                            failure = UNAVAILABLE;
                        }
                    }
                    case LINES_MISMATCH -> throw new CheckoutFailure("LINES_MISMATCH");
                    default -> throw new CheckoutFailure("UNKNOWN_RESERVATION_OUTCOME");
                }
            } catch (LostLease lost) {
                throw lost;
            } catch (RuntimeException problem) {
                failure = classify(problem, lease.id(), activeCheckoutId);
            }
            // Never retry a failed compensation. A subsequent owner will recheck the durable state.
            CheckoutResult result = compensate(lease, activeCheckoutId, failure, restart);
            if (result != null) {
                return result;
            }
            session = null;
            activeCheckoutId = null;
        }
    }

    private CheckoutResult check(CheckoutInput input, List<Line> lines) {
        var ids = input.items().stream().map(CheckoutInput.Item::skuId).toList();
        Map<String, SkuOffer> offers = new HashMap<>();
        try {
            store.catalog(() -> catalog.findSkus(ids)).forEach(offer -> offers.put(offer.sku().skuId(), offer));
        } catch (RuntimeException failure) {
            metrics.dependencyFailure("catalog");
            throw new DependencyFailure("catalog", failure);
        }
        var unavailable = ids.stream().filter(id -> !offers.containsKey(id) || !offers.get(id).available())
                .map(id -> Map.of("skuId", id)).toList();
        if (!unavailable.isEmpty()) {
            return rejected("ITEM_UNAVAILABLE", unavailable);
        }
        var changed = new ArrayList<Map<String, Object>>();
        for (var item : input.items()) {
            Line line = Line.from(offers.get(item.skuId()), item.quantity());
            lines.add(line);
            if (line.unitPriceMinor() != item.expectedPriceMinor()) {
                changed.add(Map.of("skuId", line.skuId(), "expectedPriceMinor", item.expectedPriceMinor(),
                        "currentPriceMinor", line.unitPriceMinor(), "currency", line.currency()));
            }
        }
        if (lines.stream().anyMatch(line -> !line.sellerId().equals(lines.getFirst().sellerId()))) {
            throw new CheckoutFailure("CROSS_SELLER");
        }
        if (lines.stream().anyMatch(line -> !"TWD".equals(line.currency()) || line.unitPriceMinor() % 100 != 0)) {
            throw new CheckoutFailure("INVALID_CATALOG_OFFER");
        }
        return changed.isEmpty() ? null : rejected("PRICE_CHANGED", changed);
    }

    private ReserveResult reserve(Session session) {
        try {
            return inventory.reserve(session.id(), session.deadline(),
                    session.lines().stream().map(Line::reservation).toList());
        } catch (RuntimeException failure) {
            metrics.dependencyFailure("inventory");
            throw new DependencyFailure("inventory", failure);
        }
    }

    private CheckoutResult compensate(Request lease, String checkoutId, CheckoutResult failure, boolean restart) {
        try {
            var outcome = store.compensate(lease, inventory, failure, restart);
            if (outcome.result() != null && outcome.result().status() == 201) {
                metrics.compensation("already_ordered");
            } else if (outcome.released()) {
                metrics.compensation("released");
            }
            return outcome.result();
        } catch (LostLease lost) {
            throw lost;
        } catch (RuntimeException problem) {
            logFailure("Checkout compensation failed", problem, lease.id(), checkoutId);
            metrics.compensation("failed");
            return problem instanceof UnknownCommit || failure == INTERNAL ? INTERNAL : UNAVAILABLE;
        }
    }

    private static class DependencyFailure extends RuntimeException {
        final String dependency;

        DependencyFailure(String dependency, Throwable cause) {
            super(null, cause);
            this.dependency = dependency;
        }
    }

    private CheckoutResult classify(RuntimeException failure, String requestId, String checkoutId) {
        logFailure("Checkout failed", failure, requestId, checkoutId);
        return isDatabaseFailure(failure) || failure instanceof DependencyFailure ? UNAVAILABLE : INTERNAL;
    }

    private static boolean isDatabaseFailure(Throwable failure) {
        return failure instanceof DataAccessException || failure instanceof TransactionException
                || failure instanceof org.jooq.exception.DataAccessException;
    }

    // Never log exception messages, SQL diagnostics, content hashes, or recipient data.
    private static void logFailure(String event, RuntimeException failure, String requestId, String checkoutId) {
        String reason;
        if (failure instanceof CheckoutFailure cf) {
            reason = cf.reason;
        } else if (failure instanceof DependencyFailure df) {
            reason = "DEPENDENCY_" + df.dependency.toUpperCase(Locale.ROOT);
        } else if (failure instanceof UnknownCommit) {
            reason = "UNKNOWN_COMMIT";
        } else if (isDatabaseFailure(failure)) {
            reason = "DATABASE_FAILURE";
        } else {
            reason = "UNEXPECTED_FAILURE";
        }
        Throwable root = rootCause(failure);
        String state = sqlState(failure);
        StringBuilder detail = new StringBuilder();
        detail.append(event).append(" reason=").append(reason)
                .append(" cause=").append(root.getClass().getSimpleName());
        if (state != null) {
            detail.append(" sql_state=").append(state);
        }
        if (requestId != null) {
            detail.append(" request_id=").append(requestId);
        }
        if (checkoutId != null) {
            detail.append(" checkout_id=").append(checkoutId);
        }
        log.error("{}", detail);
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static String sqlState(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof SQLException sql && sql.getSQLState() != null && !sql.getSQLState().isEmpty()) {
                return sql.getSQLState();
            }
        }
        return null;
    }
}
