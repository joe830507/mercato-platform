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
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lock order is always: the checkout's reservation row, then stock rows by SKU. Every multi-SKU path
 * goes through {@link #inLockOrder}, so overlapping checkouts queue instead of deadlocking.
 */
@Service
class InventoryService implements InventoryModuleApi {

    private static final Logger log = LoggerFactory.getLogger(InventoryService.class);

    private final InventoryRepository repository;
    private final TransactionTemplate transaction;
    private final Clock clock;

    InventoryService(InventoryRepository repository, PlatformTransactionManager transactionManager, Clock clock) {
        this.repository = repository;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
        // A savepoint inside a caller's transaction, a new transaction otherwise. A refused command
        // can then undo its own partial work without marking the caller's transaction rollback-only.
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    @Override
    public ReserveResult reserve(String checkoutId, List<ReservationLine> lines) {
        requireCheckoutId(checkoutId);
        requireDistinctLines(lines);
        return transaction.execute(tx -> {
            OffsetDateTime now = now();
            if (!repository.insertReservationIfAbsent(checkoutId, HELD, now)) {
                return replayReserve(checkoutId, lines);
            }
            // After a shortage the remaining lines are still tried, only to report every short SKU;
            // the rollback then returns whatever they took.
            List<String> unavailableSkuIds = new ArrayList<>();
            for (ReservationLine line : inLockOrder(lines)) {
                Optional<String> sellerId =
                        repository.changeStock(line.skuId(), -line.quantity(), line.quantity(), now);
                if (sellerId.isEmpty()) {
                    unavailableSkuIds.add(line.skuId());
                }
                if (!unavailableSkuIds.isEmpty()) {
                    continue;
                }
                repository.insertLine(checkoutId, line, sellerId.get());
                repository.insertCheckoutMovement(MovementType.RESERVE, checkoutId, line.skuId(),
                        sellerId.get(), -line.quantity(), line.quantity(), now);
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
        return transaction.execute(tx -> {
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
        return transaction.execute(tx -> {
            if (repository.insertReservationIfAbsent(checkoutId, RELEASED, now())) {
                return applied(RELEASED);
            }
            ReservationStatus current = lockExisting(checkoutId);
            return current == HELD
                    ? transition(tx, checkoutId, MovementType.RELEASE, RELEASED, 1, -1)
                    : unchanged(current);
        });
    }

    @Override
    public CommandResult cancelRestock(String checkoutId) {
        requireCheckoutId(checkoutId);
        return transaction.execute(tx -> {
            if (repository.insertReservationIfAbsent(checkoutId, CANCELLED_RESTOCKED, now())) {
                return applied(CANCELLED_RESTOCKED);
            }
            return switch (lockExisting(checkoutId)) {
                case HELD -> transition(
                        tx, checkoutId, MovementType.CANCEL_RESTOCK, CANCELLED_RESTOCKED, 1, -1);
                case COMMITTED -> transition(
                        tx, checkoutId, MovementType.CANCEL_RESTOCK, CANCELLED_RESTOCKED, 1, 0);
                case RELEASED -> {
                    // The stock already went back on sale; only close the checkout.
                    repository.updateReservationStatus(checkoutId, CANCELLED_RESTOCKED, now());
                    yield applied(CANCELLED_RESTOCKED);
                }
                case CANCELLED_RESTOCKED -> unchanged(CANCELLED_RESTOCKED);
            };
        });
    }

    @Override
    public CommandResult reacquire(String checkoutId) {
        requireCheckoutId(checkoutId);
        return transaction.execute(tx -> {
            Optional<ReservationStatus> current = repository.lockReservation(checkoutId);
            if (current.isEmpty()) {
                return new CommandResult(CommandResult.Outcome.NOT_FOUND, null);
            }
            return switch (current.get()) {
                case HELD -> commitHeld(tx, checkoutId);
                case RELEASED -> repository.findLines(checkoutId).isEmpty()
                        ? new CommandResult(CommandResult.Outcome.NOT_FOUND, null)
                        : transition(tx, checkoutId, MovementType.REACQUIRE, COMMITTED, -1, 0);
                case COMMITTED -> unchanged(COMMITTED);
                case CANCELLED_RESTOCKED -> rejected("Reacquire", checkoutId, CANCELLED_RESTOCKED);
            };
        });
    }

    @Override
    public AdjustmentOutcome adjustStock(StockAdjustment adjustment) {
        return transaction.execute(tx -> {
            OffsetDateTime now = now();
            repository.insertStockIfAbsent(adjustment.skuId(), adjustment.sellerId(), now);
            AdjustmentOutcome outcome = applyAdjustment(adjustment, now);
            if (outcome != AdjustmentOutcome.APPLIED) {
                tx.setRollbackOnly();
            }
            return outcome;
        });
    }

    private AdjustmentOutcome applyAdjustment(StockAdjustment adjustment, OffsetDateTime now) {
        if (!repository.insertAdjustmentIfAbsent(adjustment, now)) {
            return repository.findAdjustment(adjustment.adjustmentId()).equals(Optional.of(adjustment))
                    ? AdjustmentOutcome.ALREADY_APPLIED
                    : AdjustmentOutcome.ID_REUSED;
        }
        Optional<String> sellerId =
                repository.changeStock(adjustment.skuId(), adjustment.quantityDelta(), 0, now);
        if (sellerId.isEmpty()) {
            return AdjustmentOutcome.INSUFFICIENT_STOCK;
        }
        return sellerId.get().equals(adjustment.sellerId())
                ? AdjustmentOutcome.APPLIED
                : AdjustmentOutcome.SELLER_MISMATCH;
    }

    @Override
    public Optional<StockLevel> findStock(String skuId) {
        return repository.findStock(skuId);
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
        return transition(tx, checkoutId, MovementType.COMMIT, COMMITTED, 0, -1);
    }

    /**
     * Moves every line of a locked reservation. The signs say how a line's quantity affects each
     * counter. Only taking stock (a negative available sign) can fall short.
     */
    private CommandResult transition(
            TransactionStatus tx,
            String checkoutId,
            MovementType type,
            ReservationStatus target,
            int availableSign,
            int reservedSign
    ) {
        OffsetDateTime now = now();
        for (ReservationLine line : inLockOrder(repository.findLines(checkoutId))) {
            int availableDelta = availableSign * line.quantity();
            int reservedDelta = reservedSign * line.quantity();
            Optional<String> sellerId =
                    repository.changeStock(line.skuId(), availableDelta, reservedDelta, now);
            if (sellerId.isEmpty()) {
                tx.setRollbackOnly();
                return new CommandResult(CommandResult.Outcome.OUT_OF_STOCK, RELEASED);
            }
            repository.insertCheckoutMovement(
                    type, checkoutId, line.skuId(), sellerId.get(), availableDelta, reservedDelta, now);
        }
        repository.updateReservationStatus(checkoutId, target, now);
        return applied(target);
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

    private static void requireDistinctLines(List<ReservationLine> lines) {
        if (lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("lines must not be empty");
        }
        if (lines.stream().map(ReservationLine::skuId).distinct().count() != lines.size()) {
            throw new IllegalArgumentException("lines must not repeat a skuId");
        }
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
