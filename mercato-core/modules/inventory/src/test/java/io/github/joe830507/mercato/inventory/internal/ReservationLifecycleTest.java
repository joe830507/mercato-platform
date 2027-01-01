package io.github.joe830507.mercato.inventory.internal;

import static io.github.joe830507.mercato.inventory.api.ReservationStatus.CANCELLED_RESTOCKED;
import static io.github.joe830507.mercato.inventory.api.ReservationStatus.COMMITTED;
import static io.github.joe830507.mercato.inventory.api.ReservationStatus.HELD;
import static io.github.joe830507.mercato.inventory.api.ReservationStatus.RELEASED;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.inventory.api.CommandResult;
import io.github.joe830507.mercato.inventory.api.CommandResult.Outcome;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

class ReservationLifecycleTest extends InventoryTestBase {

    enum Command { COMMIT, RELEASE, CANCEL_RESTOCK, REACQUIRE }

    @ParameterizedTest(name = "{0} + {1} -> {2} {3}")
    @CsvSource({
            "HELD, COMMIT, APPLIED, COMMITTED",
            "HELD, RELEASE, APPLIED, RELEASED",
            "HELD, CANCEL_RESTOCK, APPLIED, CANCELLED_RESTOCKED",
            "HELD, REACQUIRE, APPLIED, COMMITTED",
            "COMMITTED, COMMIT, UNCHANGED, COMMITTED",
            "COMMITTED, RELEASE, UNCHANGED, COMMITTED",
            "COMMITTED, CANCEL_RESTOCK, APPLIED, CANCELLED_RESTOCKED",
            "COMMITTED, REACQUIRE, UNCHANGED, COMMITTED",
            "RELEASED, COMMIT, REJECTED, RELEASED",
            "RELEASED, RELEASE, UNCHANGED, RELEASED",
            "RELEASED, CANCEL_RESTOCK, APPLIED, CANCELLED_RESTOCKED",
            "RELEASED, REACQUIRE, APPLIED, COMMITTED",
            "CANCELLED_RESTOCKED, COMMIT, UNCHANGED, CANCELLED_RESTOCKED",
            "CANCELLED_RESTOCKED, RELEASE, UNCHANGED, CANCELLED_RESTOCKED",
            "CANCELLED_RESTOCKED, CANCEL_RESTOCK, UNCHANGED, CANCELLED_RESTOCKED",
            "CANCELLED_RESTOCKED, REACQUIRE, REJECTED, CANCELLED_RESTOCKED",
    })
    void transitionTable(ReservationStatus from, Command command, Outcome outcome, ReservationStatus to) {
        String a = newSku("a", 10);
        String b = newSku("b", 10);
        String checkoutId = reserved(line(a, 1), line(b, 3));
        switch (from) {
            case HELD -> { }
            case COMMITTED -> assertApplied(inventory.commit(checkoutId));
            case RELEASED -> assertApplied(inventory.release(checkoutId));
            case CANCELLED_RESTOCKED -> assertApplied(inventory.cancelRestock(checkoutId));
        }

        assertThat(send(command, checkoutId)).isEqualTo(new CommandResult(outcome, to));

        assertThat(inventory.findReservationStatus(checkoutId)).contains(to);
        assertOccupied(a, 1, to);
        assertOccupied(b, 3, to);
    }

    static Stream<List<Command>> ordersWithDuplicates() {
        List<List<Command>> orders = new ArrayList<>();
        permute(new ArrayList<>(), List.of(
                Command.COMMIT, Command.COMMIT,
                Command.RELEASE, Command.RELEASE,
                Command.CANCEL_RESTOCK, Command.CANCEL_RESTOCK), orders);
        return orders.stream().distinct();
    }

    /** Scenario A, inventory part: every order of Commit, Release and CancelRestock, each sent twice. */
    @ParameterizedTest
    @MethodSource("ordersWithDuplicates")
    void anyOrderContainingCancelRestockEndsFullyRestocked(List<Command> order) {
        String a = newSku("a", 10);
        String b = newSku("b", 10);
        String checkoutId = reserved(line(a, 1), line(b, 3));

        for (Command command : order) {
            send(command, checkoutId);
            invariantsHold();
        }

        assertThat(inventory.findReservationStatus(checkoutId)).contains(CANCELLED_RESTOCKED);
        assertStock(a, 10, 0);
        assertStock(b, 10, 0);
    }

    @ParameterizedTest
    @EnumSource(value = Command.class, names = {"RELEASE", "CANCEL_RESTOCK"})
    void closingAnUnknownCheckoutBlocksALateReservation(Command command) {
        String sku = newSku("a", 1);
        String checkoutId = newId("chk");

        assertApplied(send(command, checkoutId));
        assertThat(send(command, checkoutId).outcome()).isEqualTo(Outcome.UNCHANGED);

        assertThat(inventory.reserve(checkoutId, DEADLINE, List.of(line(sku, 1))).outcome())
                .isEqualTo(ReserveResult.Outcome.CHECKOUT_CLOSED);
        assertStock(sku, 1, 0);
    }

    @ParameterizedTest
    @EnumSource(value = Command.class, names = {"COMMIT", "REACQUIRE"})
    void takingStockForAnUnknownCheckoutIsReported(Command command) {
        String checkoutId = newId("chk");

        assertThat(send(command, checkoutId)).isEqualTo(new CommandResult(Outcome.NOT_FOUND, null));
        assertThat(inventory.findReservationStatus(checkoutId)).isEmpty();
    }

    @Test
    void reacquireNeverCommitsACheckoutThatHadNoLines() {
        String checkoutId = newId("chk");
        inventory.release(checkoutId);

        assertThat(inventory.reacquire(checkoutId).outcome()).isEqualTo(Outcome.NOT_FOUND);
        assertThat(inventory.findReservationStatus(checkoutId)).contains(RELEASED);
    }

    @Test
    void releasedCheckoutCannotReserveAgain() {
        String sku = newSku("a", 1);
        String checkoutId = reserved(line(sku, 1));
        inventory.release(checkoutId);

        assertThat(inventory.reserve(checkoutId, DEADLINE, List.of(line(sku, 1))).outcome())
                .isEqualTo(ReserveResult.Outcome.CHECKOUT_CLOSED);
        assertStock(sku, 1, 0);
    }

    @Test
    void reacquireIsAllOrNothingWhenPartOfTheStockWasSold() {
        String a = newSku("a", 1);
        String b = newSku("b", 1);
        String expired = reserved(line(a, 1), line(b, 1));
        inventory.release(expired);
        reserved(line(b, 1));

        assertThat(inventory.reacquire(expired)).isEqualTo(new CommandResult(Outcome.OUT_OF_STOCK, RELEASED));

        assertThat(inventory.findReservationStatus(expired)).contains(RELEASED);
        assertStock(a, 1, 0);
        assertStock(b, 0, 1);
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus.class, names = {"HELD", "RELEASED"})
    void lateReleaseCannotFreeReacquiredStock(ReservationStatus before) {
        String sku = newSku("a", 1);
        String checkoutId = reserved(line(sku, 1));
        if (before == RELEASED) {
            inventory.release(checkoutId);
        }

        assertThat(inventory.reacquire(checkoutId)).isEqualTo(new CommandResult(Outcome.APPLIED, COMMITTED));
        assertThat(inventory.reacquire(checkoutId).outcome()).isEqualTo(Outcome.UNCHANGED);
        assertThat(inventory.commit(checkoutId).outcome()).isEqualTo(Outcome.UNCHANGED);
        assertThat(inventory.release(checkoutId).outcome()).isEqualTo(Outcome.UNCHANGED);

        assertStock(sku, 0, 0);
    }

    private CommandResult send(Command command, String checkoutId) {
        return switch (command) {
            case COMMIT -> inventory.commit(checkoutId);
            case RELEASE -> inventory.release(checkoutId);
            case CANCEL_RESTOCK -> inventory.cancelRestock(checkoutId);
            case REACQUIRE -> inventory.reacquire(checkoutId);
        };
    }

    private void assertOccupied(String skuId, int quantity, ReservationStatus status) {
        boolean occupies = status == HELD || status == COMMITTED;
        assertStock(skuId, occupies ? 10 - quantity : 10, status == HELD ? quantity : 0);
    }

    private static void permute(List<Command> prefix, List<Command> rest, List<List<Command>> out) {
        if (rest.isEmpty()) {
            out.add(List.copyOf(prefix));
            return;
        }
        for (int i = 0; i < rest.size(); i++) {
            List<Command> next = new ArrayList<>(prefix);
            next.add(rest.get(i));
            List<Command> remaining = new ArrayList<>(rest);
            remaining.remove(i);
            permute(next, remaining, out);
        }
    }
}
