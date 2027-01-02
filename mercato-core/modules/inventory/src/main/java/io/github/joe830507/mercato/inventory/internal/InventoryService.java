package io.github.joe830507.mercato.inventory.internal;

import static io.github.joe830507.mercato.inventory.api.ReservationStatus.CANCELLED_RESTOCKED;
import static io.github.joe830507.mercato.inventory.api.ReservationStatus.COMMITTED;
import static io.github.joe830507.mercato.inventory.api.ReservationStatus.HELD;
import static io.github.joe830507.mercato.inventory.api.ReservationStatus.RELEASED;

import io.github.joe830507.mercato.inventory.api.AdjustmentOutcome;
import io.github.joe830507.mercato.inventory.api.CommandResult;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import io.github.joe830507.mercato.inventory.internal.InventoryMetrics.Operation;
import io.github.joe830507.mercato.inventory.internal.InventoryRepository.StockChange;
import io.github.joe830507.mercato.inventory.internal.jooq.tables.records.StockMovementRecord;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lock order is always: the checkout's reservation row, then stock rows by SKU. Every multi-SKU path
 * goes through {@link #inLockOrder}, so overlapping checkouts queue instead of deadlocking.
 */
@Service
@EnableConfigurationProperties(InventoryLimits.class)
class InventoryService implements InventoryModuleApi {

    private static final Logger log = LoggerFactory.getLogger(InventoryService.class);

    private final InventoryRepository repository;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final InventoryMetrics metrics;
    private final InventoryLimits limits;

    InventoryService(
            InventoryRepository repository,
            PlatformTransactionManager transactionManager,
            Clock clock,
            InventoryMetrics metrics,
            InventoryLimits limits
    ) {
        this.repository = repository;
        this.clock = clock;
        this.metrics = metrics;
        this.limits = limits;
        this.transaction = new TransactionTemplate(transactionManager);
        // A savepoint inside a caller's transaction, a new transaction otherwise. A refused command
        // can then undo its own partial work without marking the caller's transaction rollback-only.
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    @Override
    public ReserveResult reserve(String checkoutId, Instant paymentDeadlineAt, List<ReservationLine> lines) {
        requireCheckoutId(checkoutId);
        if (paymentDeadlineAt == null) {
            throw new IllegalArgumentException("paymentDeadlineAt must not be null");
        }
        requireValidLines(lines);
        return inTransaction(Operation.RESERVE, tx -> {
            Instant now = clock.instant();
            String correlationId = CorrelationId.current();
            if (!repository.insertReservationIfAbsent(checkoutId, HELD, paymentDeadlineAt, now)) {
                return replayReserve(checkoutId, lines);
            }
            // After a shortage the remaining lines are still tried, only to report every short SKU;
            // the rollback then returns whatever they took.
            List<String> unavailableSkuIds = new ArrayList<>();
            for (ReservationLine line : inLockOrder(lines)) {
                Optional<StockChange> change =
                        repository.changeStock(line.skuId(), -line.quantity(), line.quantity(), now);
                if (change.isEmpty()) {
                    unavailableSkuIds.add(line.skuId());
                }
                if (!unavailableSkuIds.isEmpty()) {
                    continue;
                }
                repository.insertLine(checkoutId, line, change.get().sellerId());
                repository.insertCheckoutMovement(MovementType.RESERVE, checkoutId, line.skuId(),
                        change.get(), -line.quantity(), line.quantity(), correlationId, now);
            }
            if (!unavailableSkuIds.isEmpty()) {
                tx.setRollbackOnly();
                return ReserveResult.outOfStock(unavailableSkuIds);
            }
            return ReserveResult.of(ReserveResult.Outcome.RESERVED);
        });
    }

    private ReserveResult replayReserve(String checkoutId, List<ReservationLine> lines) {
        ReservationStatus status = lockExisting(checkoutId);
        if (status == RELEASED || status == CANCELLED_RESTOCKED) {
            return ReserveResult.of(ReserveResult.Outcome.CHECKOUT_CLOSED);
        }
        boolean sameLines = new HashSet<>(repository.findLines(checkoutId)).equals(new HashSet<>(lines));
        return ReserveResult.of(sameLines
                ? ReserveResult.Outcome.ALREADY_RESERVED
                : ReserveResult.Outcome.LINES_MISMATCH);
    }

    @Override
    public CommandResult commit(String checkoutId) {
        requireCheckoutId(checkoutId);
        return inTransaction(Operation.COMMAND, tx -> {
            Optional<ReservationStatus> current = repository.lockReservation(checkoutId);
            if (current.isEmpty()) {
                return new CommandResult(CommandResult.Outcome.NOT_FOUND, null);
            }
            return switch (current.get()) {
                case HELD -> commitHeld(tx, checkoutId);
                case COMMITTED, CANCELLED_RESTOCKED -> unchanged(current.get());
                case RELEASED -> rejected("Commit", checkoutId, RELEASED);
            };
        });
    }

    @Override
    public CommandResult release(String checkoutId) {
        requireCheckoutId(checkoutId);
        return inTransaction(Operation.COMMAND, tx -> {
            if (repository.insertReservationIfAbsent(checkoutId, RELEASED, null, clock.instant())) {
                return applied(RELEASED);
            }
            ReservationStatus current = lockExisting(checkoutId);
            return current == HELD
                    ? transition(tx, checkoutId, MovementType.RELEASE, current, RELEASED, 1, -1)
                    : unchanged(current);
        });
    }

    @Override
    public CommandResult cancelRestock(String checkoutId) {
        requireCheckoutId(checkoutId);
        return inTransaction(Operation.COMMAND, tx -> {
            if (repository.insertReservationIfAbsent(checkoutId, CANCELLED_RESTOCKED, null, clock.instant())) {
                return applied(CANCELLED_RESTOCKED);
            }
            return switch (lockExisting(checkoutId)) {
                case HELD -> transition(
                        tx, checkoutId, MovementType.CANCEL_RESTOCK, HELD, CANCELLED_RESTOCKED, 1, -1);
                case COMMITTED -> transition(
                        tx, checkoutId, MovementType.CANCEL_RESTOCK, COMMITTED, CANCELLED_RESTOCKED, 1, 0);
                case RELEASED -> {
                    // The stock already went back on sale; only close the checkout.
                    repository.updateReservationStatus(checkoutId, RELEASED, CANCELLED_RESTOCKED, clock.instant());
                    yield applied(CANCELLED_RESTOCKED);
                }
                case CANCELLED_RESTOCKED -> unchanged(CANCELLED_RESTOCKED);
            };
        });
    }

    @Override
    public CommandResult reacquire(String checkoutId) {
        requireCheckoutId(checkoutId);
        return inTransaction(Operation.COMMAND, tx -> {
            Optional<ReservationStatus> current = repository.lockReservation(checkoutId);
            if (current.isEmpty()) {
                return new CommandResult(CommandResult.Outcome.NOT_FOUND, null);
            }
            return switch (current.get()) {
                case HELD -> commitHeld(tx, checkoutId);
                case RELEASED -> repository.findLines(checkoutId).isEmpty()
                        ? new CommandResult(CommandResult.Outcome.NOT_FOUND, null)
                        : transition(tx, checkoutId, MovementType.REACQUIRE, RELEASED, COMMITTED, -1, 0);
                case COMMITTED -> unchanged(COMMITTED);
                case CANCELLED_RESTOCKED -> rejected("Reacquire", checkoutId, CANCELLED_RESTOCKED);
            };
        });
    }

    @Override
    public AdjustmentOutcome adjustStock(StockAdjustment adjustment) {
        return adjust(adjustment).outcome();
    }

    /**
     * @param movement the ledger row with the quantities before and after; for {@code ALREADY_APPLIED}
     *     the one written the first time, empty for every refusal
     * @param refusedStock locked snapshot for quantity refusals only, captured before rollback
     */
    record AdjustmentResult(AdjustmentOutcome outcome, Optional<StockMovementRecord> movement, StockLevel refusedStock) {

        private static AdjustmentResult refused(AdjustmentOutcome outcome) {
            return new AdjustmentResult(outcome, Optional.empty(), null);
        }
    }

    AdjustmentResult adjust(StockAdjustment adjustment) {
        AdjustmentResult result = inTransaction(Operation.ADJUST, tx -> {
            AdjustmentResult applied = applyAdjustment(adjustment, clock.instant());
            if (applied.outcome() != AdjustmentOutcome.APPLIED) {
                tx.setRollbackOnly();
            }
            return applied;
        });
        if (result.outcome() == AdjustmentOutcome.APPLIED) {
            metrics.adjusted(adjustment.quantityDelta());
        }
        return result;
    }

    /**
     * The stock row is locked before the key is looked up and the stock changed, so the order of a
     * SKU's movements is the order in which they took effect.
     */
    private AdjustmentResult applyAdjustment(StockAdjustment adjustment, Instant now) {
        repository.insertStockIfAbsent(adjustment.skuId(), adjustment.sellerId(), now);
        StockLevel locked = repository.lockStock(adjustment.skuId())
                .orElseThrow(() -> new IllegalStateException("Stock vanished: " + adjustment.skuId()));
        if (!locked.sellerId().equals(adjustment.sellerId())) {
            log.error("Stock seller mismatch: sku_id={}, stock_seller_id={}, given_seller_id={}",
                    adjustment.skuId(), locked.sellerId(), adjustment.sellerId());
            return AdjustmentResult.refused(AdjustmentOutcome.SELLER_MISMATCH);
        }
        Optional<StockMovementRecord> previous = repository.findAdjustment(adjustment.adjustmentId());
        if (previous.isPresent()) {
            return sameContent(previous.get(), adjustment)
                    ? new AdjustmentResult(AdjustmentOutcome.ALREADY_APPLIED, previous, null)
                    : AdjustmentResult.refused(AdjustmentOutcome.ID_REUSED);
        }
        Optional<StockChange> change =
                repository.changeStock(adjustment.skuId(), adjustment.quantityDelta(), 0, now);
        if (change.isEmpty()) {
            // Removing stock can only run short, adding stock can only run over.
            return new AdjustmentResult(adjustment.quantityDelta() < 0
                    ? AdjustmentOutcome.INSUFFICIENT_STOCK
                    : AdjustmentOutcome.STOCK_LIMIT_EXCEEDED, Optional.empty(), locked);
        }
        Optional<StockMovementRecord> movement =
                repository.insertAdjustmentIfAbsent(adjustment, change.get(), now);
        // Empty only if another SKU's adjustment took the same key in the meantime.
        return movement.isPresent()
                ? new AdjustmentResult(AdjustmentOutcome.APPLIED, movement, null)
                : AdjustmentResult.refused(AdjustmentOutcome.ID_REUSED);
    }

    private static boolean sameContent(StockMovementRecord movement, StockAdjustment adjustment) {
        return movement.getSkuId().equals(adjustment.skuId())
                && movement.getAvailableDelta() == adjustment.quantityDelta()
                && movement.getReason().equals(adjustment.reason());
    }

    @Override
    public Optional<StockLevel> findStock(String skuId) {
        return Optional.ofNullable(repository.stocks(List.of(skuId)).get(skuId));
    }

    @Override
    public List<StockLevel> findStocks(Collection<String> skuIds) {
        return List.copyOf(repository.stocks(skuIds).values());
    }

    @Override
    public Set<String> findInStockSkuIds(Collection<String> skuIds) {
        return skuIds.isEmpty() ? Set.of() : repository.findInStockSkuIds(skuIds.toArray(String[]::new));
    }

    @Override
    public Optional<ReservationStatus> findReservationStatus(String checkoutId) {
        return repository.findReservationStatus(checkoutId);
    }

    private CommandResult commitHeld(TransactionStatus tx, String checkoutId) {
        return transition(tx, checkoutId, MovementType.COMMIT, HELD, COMMITTED, 0, -1);
    }

    /**
     * Moves every line of a locked reservation. The signs say how a line's quantity affects each
     * counter. Taking stock (a negative available sign) can fall short; returning sold stock (which
     * adds to the total) can run over the limit.
     */
    private CommandResult transition(
            TransactionStatus tx,
            String checkoutId,
            MovementType type,
            ReservationStatus current,
            ReservationStatus target,
            int availableSign,
            int reservedSign
    ) {
        Instant now = clock.instant();
        String correlationId = CorrelationId.current();
        for (ReservationLine line : inLockOrder(repository.findLines(checkoutId))) {
            int availableDelta = availableSign * line.quantity();
            int reservedDelta = reservedSign * line.quantity();
            Optional<StockChange> change =
                    repository.changeStock(line.skuId(), availableDelta, reservedDelta, now);
            if (change.isEmpty()) {
                tx.setRollbackOnly();
                return new CommandResult(availableSign < 0
                        ? CommandResult.Outcome.OUT_OF_STOCK
                        : CommandResult.Outcome.STOCK_LIMIT_EXCEEDED, current);
            }
            repository.insertCheckoutMovement(type, checkoutId, line.skuId(), change.get(),
                    availableDelta, reservedDelta, correlationId, now);
        }
        repository.updateReservationStatus(checkoutId, current, target, now);
        return applied(target);
    }

    /** Every stock write goes through here: a savepoint or transaction with bounded waits. */
    private <T> T inTransaction(Operation operation, TransactionCallback<T> work) {
        try {
            return transaction.execute(tx -> {
                repository.limitWaits();
                return work.doInTransaction(tx);
            });
        } catch (TransactionSystemException e) {
            // After the transaction timeout the connection is gone, so the rollback fails too and would
            // hide why: rethrow the failure that caused it.
            if (e.getApplicationException() instanceof RuntimeException cause) {
                cause.addSuppressed(e);
                throw cause;
            }
            throw e;
        } catch (RuntimeException e) {
            metrics.countLockTimeout(operation, e);
            throw e;
        }
    }

    private ReservationStatus lockExisting(String checkoutId) {
        return repository.lockReservation(checkoutId)
                .orElseThrow(() -> new IllegalStateException("Reservation vanished: " + checkoutId));
    }

    private static CommandResult applied(ReservationStatus status) {
        return new CommandResult(CommandResult.Outcome.APPLIED, status);
    }

    private static CommandResult unchanged(ReservationStatus status) {
        return new CommandResult(CommandResult.Outcome.UNCHANGED, status);
    }

    private static CommandResult rejected(String command, String checkoutId, ReservationStatus status) {
        log.warn("{} rejected: checkout_id={} is {}", command, checkoutId, status);
        return new CommandResult(CommandResult.Outcome.REJECTED, status);
    }

    /** Sorted in Java, not SQL, so that every path agrees regardless of database collation. */
    private static List<ReservationLine> inLockOrder(Collection<ReservationLine> lines) {
        return lines.stream().sorted(Comparator.comparing(ReservationLine::skuId)).toList();
    }

    private static void requireCheckoutId(String checkoutId) {
        if (checkoutId == null || checkoutId.isBlank()) {
            throw new IllegalArgumentException("checkoutId must not be blank");
        }
    }

    private void requireValidLines(List<ReservationLine> lines) {
        if (lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("lines must not be empty");
        }
        if (lines.size() > limits.maxDistinctSkus()) {
            throw new IllegalArgumentException("too many distinct SKUs");
        }
        if (lines.stream().map(ReservationLine::skuId).distinct().count() != lines.size()) {
            throw new IllegalArgumentException("lines must not repeat a skuId");
        }
        // Checked here and not in ReservationLine, which also reads lines stored under an older limit.
        if (lines.stream().anyMatch(line -> line.quantity() > limits.maxQtyPerSku())) {
            throw new IllegalArgumentException("quantity must not exceed " + limits.maxQtyPerSku());
        }
    }
}
