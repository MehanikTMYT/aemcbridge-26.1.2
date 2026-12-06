package dev.colonialfleet.aemcbridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import appeng.api.stacks.AEItemKey;

import com.minecolonies.api.colony.requestsystem.request.RequestState;
import com.minecolonies.api.colony.requestsystem.requestable.Burnable;
import com.minecolonies.api.colony.requestsystem.requestable.Food;
import com.minecolonies.api.colony.requestsystem.requestable.Stack;
import com.minecolonies.api.colony.requestsystem.requestable.StackList;
import com.minecolonies.api.colony.requestsystem.requestable.Tool;

import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Phase E1 (exact key) and Phase E4 (request scope).
 * <p>
 * Two separate identity models are under test and are deliberately never conflated: AE2's
 * {@link AEItemKey}, which is strict, and MineColonies' request matching, which is configurably
 * fuzzy. The bridge's rule is that it only accepts requests MineColonies itself declares exact, and
 * then hands the resulting stack to AE2's own key constructor without reinterpreting it.
 */
@BootstrapMinecraft
class ExactIdentityTest {

    private static ItemStack plainPickaxe() {
        return new ItemStack(Items.DIAMOND_PICKAXE);
    }

    private static ItemStack damagedPickaxe() {
        ItemStack stack = new ItemStack(Items.DIAMOND_PICKAXE);
        stack.set(DataComponents.DAMAGE, 42);
        return stack;
    }

    private static ItemStack renamedPickaxe() {
        ItemStack stack = new ItemStack(Items.DIAMOND_PICKAXE);
        stack.set(DataComponents.CUSTOM_NAME, Component.literal("Colony Digger"));
        return stack;
    }

    /**
     * A genuinely enchanted stack. Enchantments live in a dynamic registry, so the holder is looked
     * up through the vanilla datapack registry set rather than a built-in one.
     */
    private static ItemStack enchantedPickaxe() {
        var enchantments = net.minecraft.data.registries.VanillaRegistries.createLookup()
                .lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT);
        var efficiency = enchantments.getOrThrow(net.minecraft.world.item.enchantment.Enchantments.EFFICIENCY);
        var mutable = new net.minecraft.world.item.enchantment.ItemEnchantments.Mutable(
                net.minecraft.world.item.enchantment.ItemEnchantments.EMPTY);
        mutable.set(efficiency, 3);
        ItemStack stack = new ItemStack(Items.DIAMOND_PICKAXE);
        stack.set(DataComponents.ENCHANTMENTS, mutable.toImmutable());
        return stack;
    }

    private static ItemStack unbreakablePickaxe() {
        ItemStack stack = new ItemStack(Items.DIAMOND_PICKAXE);
        stack.set(DataComponents.UNBREAKABLE, net.minecraft.util.Unit.INSTANCE);
        return stack;
    }

    // ------------------------------------------------------------------ AE2 key identity

    @Nested
    @DisplayName("AE2 canonical key identity")
    class KeyIdentity {

        @Test
        @DisplayName("E1.4 a plain item maps to a stable key that equals itself")
        void plainItemExactMatch() {
            AEItemKey a = AEItemKey.of(plainPickaxe());
            AEItemKey b = AEItemKey.of(plainPickaxe());
            assertNotNull(a);
            assertEquals(a, b);
            assertEquals(a.hashCode(), b.hashCode());
        }

        @Test
        @DisplayName("E1.5 an item with an added component is a DIFFERENT key from the plain one")
        void componentBearingIsDistinct() {
            AEItemKey plain = AEItemKey.of(plainPickaxe());
            AEItemKey unbreakable = AEItemKey.of(unbreakablePickaxe());
            assertNotEquals(plain, unbreakable);
        }

        @Test
        @DisplayName("E1.5 enchanted != unenchanted, with a real enchantment holder")
        void enchantedIsDistinctFromPlain() {
            assertNotEquals(AEItemKey.of(plainPickaxe()), AEItemKey.of(enchantedPickaxe()));
            assertTrue(AEItemKey.of(enchantedPickaxe()).hasComponents());
            assertFalse(AEItemKey.of(plainPickaxe()).hasComponents());
        }

        @Test
        @DisplayName("E1.5 two different enchantment levels are two different keys")
        void enchantmentLevelIsPartOfIdentity() {
            var enchantments = net.minecraft.data.registries.VanillaRegistries.createLookup()
                    .lookupOrThrow(net.minecraft.core.registries.Registries.ENCHANTMENT);
            var efficiency = enchantments.getOrThrow(
                    net.minecraft.world.item.enchantment.Enchantments.EFFICIENCY);

            ItemStack level3 = new ItemStack(Items.DIAMOND_PICKAXE);
            var m3 = new net.minecraft.world.item.enchantment.ItemEnchantments.Mutable(
                    net.minecraft.world.item.enchantment.ItemEnchantments.EMPTY);
            m3.set(efficiency, 3);
            level3.set(DataComponents.ENCHANTMENTS, m3.toImmutable());

            ItemStack level4 = new ItemStack(Items.DIAMOND_PICKAXE);
            var m4 = new net.minecraft.world.item.enchantment.ItemEnchantments.Mutable(
                    net.minecraft.world.item.enchantment.ItemEnchantments.EMPTY);
            m4.set(efficiency, 4);
            level4.set(DataComponents.ENCHANTMENTS, m4.toImmutable());

            assertNotEquals(AEItemKey.of(level3), AEItemKey.of(level4));
        }

        @Test
        @DisplayName("E1.5 an exact request for an enchanted item keeps the enchantment")
        void enchantedExactRequestPreservesEnchantment() {
            ItemStack enchanted = enchantedPickaxe();
            Stack requestable = new Stack(enchanted, true, true, ItemStack.EMPTY, 1, 1);
            ExactRequestTarget target = ExactRequestTarget.tryResolve(
                    FakeRequest.of(requestable, RequestState.IN_PROGRESS));
            assertNotNull(target);
            assertEquals(AEItemKey.of(enchanted), AEItemKey.of(target.exactStack()));
            assertNotEquals(AEItemKey.of(plainPickaxe()), AEItemKey.of(target.exactStack()));
        }

        @Test
        @DisplayName("E1.6 renamed != default")
        void renamedIsDistinct() {
            assertNotEquals(AEItemKey.of(plainPickaxe()), AEItemKey.of(renamedPickaxe()));
        }

        @Test
        @DisplayName("E1.7 a different damage value is a different key")
        void damageIsDistinct() {
            assertNotEquals(AEItemKey.of(plainPickaxe()), AEItemKey.of(damagedPickaxe()));
        }

        @Test
        @DisplayName("two differently-named items are distinct from each other, not just from plain")
        void twoPatchesAreDistinctFromEachOther() {
            ItemStack one = new ItemStack(Items.DIAMOND_PICKAXE);
            one.set(DataComponents.CUSTOM_NAME, Component.literal("A"));
            ItemStack two = new ItemStack(Items.DIAMOND_PICKAXE);
            two.set(DataComponents.CUSTOM_NAME, Component.literal("B"));
            assertNotEquals(AEItemKey.of(one), AEItemKey.of(two));
        }

        @Test
        @DisplayName("hasComponents() reflects the components PATCH, per the Round 15 semantics")
        void hasComponentsFollowsThePatch() {
            // A plain diamond pickaxe carries a non-empty merged component map (max_damage etc.) but
            // an EMPTY patch. hasComponents() must follow the patch, not the merged view -- that is
            // exactly the distinction the upstream 9b099627d fix restored.
            assertFalse(AEItemKey.of(plainPickaxe()).hasComponents(),
                    "plain item has an empty components patch");
            assertTrue(AEItemKey.of(renamedPickaxe()).hasComponents(),
                    "renamed item has a non-empty components patch");
        }

        @Test
        @DisplayName("count is not part of key identity")
        void countIsNotIdentity() {
            ItemStack one = new ItemStack(Items.COBBLESTONE, 1);
            ItemStack many = new ItemStack(Items.COBBLESTONE, 64);
            assertEquals(AEItemKey.of(one), AEItemKey.of(many));
        }
    }

    // ------------------------------------------------------------------ request eligibility

    @Nested
    @DisplayName("exact-request eligibility")
    class Eligibility {

        @Test
        @DisplayName("a fully-exact Stack request resolves to one concrete stack")
        void exactStackAccepted() {
            Stack requestable = new Stack(new ItemStack(Items.COBBLESTONE), true, true, ItemStack.EMPTY, 10, 1);
            ExactRequestTarget target = ExactRequestTarget.tryResolve(
                    FakeRequest.of(requestable, RequestState.IN_PROGRESS));
            assertNotNull(target);
            assertEquals(10, target.stillNeeded());
            assertTrue(ItemStack.isSameItemSameComponents(new ItemStack(Items.COBBLESTONE), target.exactStack()));
            assertEquals(1, target.exactStack().getCount(), "the target is normalised to a single item");
        }

        @Test
        @DisplayName("a component-bearing exact request keeps ALL of its components")
        void exactStackPreservesComponents() {
            Stack requestable = new Stack(renamedPickaxe(), true, true, ItemStack.EMPTY, 1, 1);
            ExactRequestTarget target = ExactRequestTarget.tryResolve(
                    FakeRequest.of(requestable, RequestState.IN_PROGRESS));
            assertNotNull(target);
            assertEquals(AEItemKey.of(renamedPickaxe()), AEItemKey.of(target.exactStack()));
            assertNotEquals(AEItemKey.of(plainPickaxe()), AEItemKey.of(target.exactStack()));
        }

        @Test
        @DisplayName("E1.8 a Stack that does not match NBT is a fuzzy request and is rejected")
        void nbtInsensitiveStackRejected() {
            Stack requestable = new Stack(renamedPickaxe(), true, false, ItemStack.EMPTY, 1, 1);
            assertNull(ExactRequestTarget.tryResolve(FakeRequest.of(requestable, RequestState.IN_PROGRESS)));
        }

        @Test
        @DisplayName("E1.8 a Stack that does not match damage is a fuzzy request and is rejected")
        void damageInsensitiveStackRejected() {
            Stack requestable = new Stack(damagedPickaxe(), false, true, ItemStack.EMPTY, 1, 1);
            assertNull(ExactRequestTarget.tryResolve(FakeRequest.of(requestable, RequestState.IN_PROGRESS)));
        }

        @Test
        @DisplayName("E1.8 a StackList (alternatives) is rejected")
        void stackListRejected() {
            StackList requestable = new StackList(
                    List.of(new ItemStack(Items.OAK_PLANKS), new ItemStack(Items.SPRUCE_PLANKS)),
                    "planks", 4, 1);
            assertNull(ExactRequestTarget.tryResolve(FakeRequest.of(requestable, RequestState.IN_PROGRESS)));
        }

        @Test
        @DisplayName("E1.8 a Tool-class request is rejected")
        void toolRejected() {
            Tool requestable = new Tool(
                    com.minecolonies.api.equipment.ModEquipmentTypes.pickaxe.get(), 1, 5);
            assertNull(ExactRequestTarget.tryResolve(FakeRequest.of(requestable, RequestState.IN_PROGRESS)));
        }

        @Test
        @DisplayName("E1.8 a Food-category request is rejected")
        void foodRejected() {
            assertNull(ExactRequestTarget.tryResolve(
                    FakeRequest.of(new Food(4, 0), RequestState.IN_PROGRESS)));
        }

        @Test
        @DisplayName("E1.8 a Burnable (fuel-class) request is rejected")
        void burnableRejected() {
            assertNull(ExactRequestTarget.tryResolve(
                    FakeRequest.of(new Burnable(4), RequestState.IN_PROGRESS)));
        }

        @Test
        @DisplayName("E4 a cancelled request is never serviceable")
        void cancelledRejected() {
            Stack requestable = new Stack(new ItemStack(Items.COBBLESTONE), true, true, ItemStack.EMPTY, 10, 1);
            assertNull(ExactRequestTarget.tryResolve(FakeRequest.of(requestable, RequestState.CANCELLED)));
        }

        @Test
        @DisplayName("E4 a completed / received / overruled / failed request is never serviceable")
        void terminalStatesRejected() {
            Stack requestable = new Stack(new ItemStack(Items.COBBLESTONE), true, true, ItemStack.EMPTY, 10, 1);
            for (RequestState settled : List.of(RequestState.COMPLETED, RequestState.RECEIVED,
                    RequestState.OVERRULED, RequestState.FAILED, RequestState.FINALIZING,
                    RequestState.RESOLVED)) {
                assertNull(ExactRequestTarget.tryResolve(FakeRequest.of(requestable, settled)),
                        settled + " must not be serviceable");
                assertTrue(ExactRequestTarget.isSettled(FakeRequest.of(requestable, settled)));
            }
        }

        @Test
        @DisplayName("a live in-progress request is not settled")
        void liveStatesAccepted() {
            Stack requestable = new Stack(new ItemStack(Items.COBBLESTONE), true, true, ItemStack.EMPTY, 10, 1);
            for (RequestState live : List.of(RequestState.CREATED, RequestState.ASSIGNED,
                    RequestState.IN_PROGRESS)) {
                assertFalse(ExactRequestTarget.isSettled(FakeRequest.of(requestable, live)));
            }
        }
    }
}
