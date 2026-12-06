package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Phase E1 -- transfer arithmetic. Pure, so it can be exhaustive.
 */
class TransferMathTest {

    @Nested
    @DisplayName("bounded transfer amount")
    class BoundedAmount {

        @Test
        @DisplayName("E1.9  requested 10 / stored 10 / space 10 -> move 10")
        void allThreeSufficient() {
            assertEquals(10, TransferMath.safeTransferAmount(10, 10, 10));
        }

        @Test
        @DisplayName("E1.10 requested 10 / stored 6 / space 10 -> move 6 (storage is the bound)")
        void storageIsTheBound() {
            assertEquals(6, TransferMath.safeTransferAmount(10, 6, 10));
        }

        @Test
        @DisplayName("E1.11 requested 10 / stored 10 / space 4 -> move 4 (warehouse is the bound)")
        void warehouseIsTheBound() {
            assertEquals(4, TransferMath.safeTransferAmount(10, 10, 4));
        }

        @Test
        @DisplayName("E1.12 stored 0 -> move 0")
        void nothingStored() {
            assertEquals(0, TransferMath.safeTransferAmount(10, 0, 10));
        }

        @Test
        @DisplayName("E1.13 warehouse full -> move 0")
        void warehouseFull() {
            assertEquals(0, TransferMath.safeTransferAmount(10, 10, 0));
        }

        @Test
        @DisplayName("request already satisfied -> move 0")
        void nothingNeeded() {
            assertEquals(0, TransferMath.safeTransferAmount(0, 64, 64));
        }

        @Test
        @DisplayName("negative inputs never produce a negative or inflated amount")
        void negativesAreClamped() {
            assertEquals(0, TransferMath.safeTransferAmount(-5, 10, 10));
            assertEquals(0, TransferMath.safeTransferAmount(10, -5, 10));
            assertEquals(0, TransferMath.safeTransferAmount(10, 10, -5));
        }

        @Test
        @DisplayName("the result is never above any single bound, over a wide sweep")
        void neverExceedsAnyBound() {
            for (long needed = 0; needed <= 20; needed++) {
                for (long stored = 0; stored <= 20; stored++) {
                    for (long space = 0; space <= 20; space++) {
                        long amount = TransferMath.safeTransferAmount(needed, stored, space);
                        assertTrue(amount >= 0, "negative amount");
                        assertTrue(amount <= needed, "exceeded need");
                        assertTrue(amount <= stored, "exceeded stored");
                        assertTrue(amount <= space, "exceeded space");
                    }
                }
            }
        }
    }

    @Nested
    @DisplayName("escrow invariant")
    class Escrow {

        @Test
        @DisplayName("full insert leaves nothing in escrow")
        void fullInsert() {
            assertEquals(0, TransferMath.escrowRemainder(10, 10));
            assertTrue(TransferMath.invariantHolds(10, 10, 0));
        }

        @Test
        @DisplayName("partial insert escrows exactly the shortfall")
        void partialInsert() {
            assertEquals(4, TransferMath.escrowRemainder(10, 6));
            assertTrue(TransferMath.invariantHolds(10, 6, 4));
        }

        @Test
        @DisplayName("a rejected insert escrows the whole extraction -- never a loss")
        void nothingAccepted() {
            assertEquals(10, TransferMath.escrowRemainder(10, 0));
            assertTrue(TransferMath.invariantHolds(10, 0, 10));
        }

        @Test
        @DisplayName("a destination claiming more than was offered is rejected, not absorbed")
        void impossibleInsertIsRefused() {
            assertThrows(IllegalStateException.class, () -> TransferMath.escrowRemainder(5, 6));
        }

        @Test
        @DisplayName("the invariant rejects any accounting that does not balance")
        void invariantDetectsImbalance() {
            assertFalse(TransferMath.invariantHolds(10, 6, 3));
            assertFalse(TransferMath.invariantHolds(10, 6, 5));
        }
    }
}
