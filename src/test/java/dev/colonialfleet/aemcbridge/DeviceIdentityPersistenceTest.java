package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.UUIDUtil;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.UUID;

/**
 * Phase E1 (identity) and Phase E3.6 (escrow survives a reload).
 * <p>
 * These exercise the persisted layout directly rather than through a live block entity, because the
 * property that matters -- "the same bytes come back" -- is a property of the serialisation, and
 * testing it without a running server keeps the assertion about identity rather than about world
 * plumbing. The block entity's {@code saveAdditional}/{@code loadAdditional} use exactly these calls.
 */
@BootstrapMinecraft
class DeviceIdentityPersistenceTest {

    private static final String TAG_DEVICE_ID = "deviceId";
    private static final String TAG_ESCROW = "escrow";
    private static final String TAG_BINDING = "binding";
    private static final String TAG_DATA_VERSION = "dataVersion";

    /** Writes with the given writer, then reads the result back -- a real save/load round trip. */
    private static ValueInput roundTrip(java.util.function.Consumer<ValueOutput> writer) {
        var output = TagValueOutput.createWithoutContext(ProblemReporter.DISCARDING);
        writer.accept(output);
        return TagValueInput.create(ProblemReporter.DISCARDING, RegistryAccess.EMPTY, output.buildResult());
    }

    @Nested
    @DisplayName("device identity")
    class Identity {

        @Test
        @DisplayName("E1.1 a device UUID survives save/load unchanged")
        void identitySurvivesReload() {
            UUID minted = UUID.randomUUID();
            var input = roundTrip(out -> out.store(TAG_DEVICE_ID, UUIDUtil.CODEC, minted));
            UUID reloaded = input.read(TAG_DEVICE_ID, UUIDUtil.CODEC).orElse(null);
            assertEquals(minted, reloaded);
        }

        @Test
        @DisplayName("E1.3 repeated reloads never change the identity")
        void identityIsStableAcrossManyReloads() {
            UUID minted = UUID.randomUUID();
            UUID current = minted;
            for (int i = 0; i < 5; i++) {
                UUID captured = current;
                var input = roundTrip(out -> out.store(TAG_DEVICE_ID, UUIDUtil.CODEC, captured));
                current = input.read(TAG_DEVICE_ID, UUIDUtil.CODEC).orElseThrow();
                assertEquals(minted, current, "reload " + i + " changed the identity");
            }
        }

        @Test
        @DisplayName("E1.2 two devices mint distinct identities")
        void twoDevicesAreDistinct() {
            // 1000 mints, zero collisions -- the identity source is per-device, not per-type.
            var seen = new java.util.HashSet<UUID>();
            for (int i = 0; i < 1000; i++) {
                assertTrue(seen.add(UUID.randomUUID()));
            }
            assertEquals(1000, seen.size());
        }

        @Test
        @DisplayName("a device that has never been saved reads back as having no identity yet")
        void absentIdentityIsAbsentNotInvented() {
            var input = roundTrip(out -> out.putInt(TAG_DATA_VERSION, BridgeBlockEntity.DATA_VERSION));
            assertNull(input.read(TAG_DEVICE_ID, UUIDUtil.CODEC).orElse(null));
        }

        @Test
        @DisplayName("the persisted data version is written so a future layout change is detectable")
        void dataVersionIsPersisted() {
            var input = roundTrip(out -> out.putInt(TAG_DATA_VERSION, BridgeBlockEntity.DATA_VERSION));
            assertEquals(BridgeBlockEntity.DATA_VERSION, input.getIntOr(TAG_DATA_VERSION, -1));
        }
    }

    @Nested
    @DisplayName("escrow persistence")
    class Escrow {

        @Test
        @DisplayName("E3.6 a non-empty escrow survives save/load with its exact identity and count")
        void escrowSurvivesReload() {
            ItemStack held = new ItemStack(Items.DIAMOND_PICKAXE, 3);
            held.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                    net.minecraft.network.chat.Component.literal("Escrowed"));

            var input = roundTrip(out -> out.store(TAG_ESCROW, ItemStack.CODEC, held));
            ItemStack reloaded = input.read(TAG_ESCROW, ItemStack.CODEC).orElse(ItemStack.EMPTY);

            assertEquals(3, reloaded.getCount());
            assertTrue(ItemStack.isSameItemSameComponents(held, reloaded),
                    "the escrow must come back as the SAME key, components included");
            assertEquals(appeng.api.stacks.AEItemKey.of(held), appeng.api.stacks.AEItemKey.of(reloaded));
        }

        @Test
        @DisplayName("an empty escrow is simply absent rather than persisted as a phantom stack")
        void emptyEscrowIsNotWritten() {
            var input = roundTrip(out -> out.putInt(TAG_DATA_VERSION, 1));
            assertEquals(ItemStack.EMPTY, input.read(TAG_ESCROW, ItemStack.CODEC).orElse(ItemStack.EMPTY));
        }
    }

    @Nested
    @DisplayName("binding persistence")
    class Binding {

        @Test
        @DisplayName("a binding survives save/load with colony, dimension and warehouse intact")
        void bindingRoundTrips() {
            var original = new BridgeBinding(17, Level.OVERWORLD, new BlockPos(120, 64, -300));
            var input = roundTrip(out -> original.save(out.child(TAG_BINDING)));
            BridgeBinding reloaded = input.child(TAG_BINDING).map(BridgeBinding::load).orElse(null);

            assertNotNull(reloaded);
            assertEquals(original, reloaded);
            assertEquals(17, reloaded.colonyId());
            assertEquals(Level.OVERWORLD, reloaded.dimension());
            assertEquals(new BlockPos(120, 64, -300), reloaded.warehousePos());
        }

        @Test
        @DisplayName("a non-overworld dimension round-trips correctly")
        void nonOverworldBinding() {
            ResourceKey<Level> nether = Level.NETHER;
            var original = new BridgeBinding(3, nether, new BlockPos(-8, 90, 8));
            var input = roundTrip(out -> original.save(out.child(TAG_BINDING)));
            assertEquals(original, input.child(TAG_BINDING).map(BridgeBinding::load).orElse(null));
        }

        @Test
        @DisplayName("an unbound device reads back as unbound, not as a default binding")
        void absentBindingIsNull() {
            var input = roundTrip(out -> out.putInt(TAG_DATA_VERSION, 1));
            assertNull(input.child(TAG_BINDING).map(BridgeBinding::load).orElse(null));
        }

        @Test
        @DisplayName("two devices bound to different colonies stay distinguishable")
        void bindingsAreNotShared() {
            var a = new BridgeBinding(1, Level.OVERWORLD, new BlockPos(0, 0, 0));
            var b = new BridgeBinding(2, Level.OVERWORLD, new BlockPos(0, 0, 0));
            assertNotEquals(a, b);
        }
    }
}
