package dev.colonialfleet.aemcbridge;

import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Makes real {@link net.minecraft.world.item.ItemStack}s constructible in a plain JUnit JVM.
 *
 * <h2>Why this is needed</h2>
 * The moddev harness runs {@code SharedConstants.tryDetectVersion()}, {@code Bootstrap.bootStrap()}
 * and {@code ServerModLoader.load(true)}, which populates the registries. It does not bind item
 * <em>default</em> data components: since 26.1.2 those are baked onto each item's registry holder
 * during a server resource reload, and no reload happens in a unit-test JVM. Until that happens,
 * {@code new ItemStack(Items.X)} fails with "Components not bound yet".
 *
 * <h2>What this does, and the honest limits of it</h2>
 * It binds an <em>empty</em> default component map to every item holder that has none. It does not
 * try to reproduce vanilla's real defaults: running the real initializers requires datapack-defined
 * tags (for instance {@code Item.Properties.fireResistant()} resolves
 * {@code #minecraft:damage_type/is_fire}) that no datapack has loaded here.
 * <p>
 * That limitation does not weaken anything these tests assert. AE2 key identity is defined on the
 * component <em>patch</em> -- {@code AEItemKey.hasComponents()} is {@code !isComponentsPatchEmpty()},
 * per the Round 15 semantics -- and a patch is exactly what {@code stack.set(...)} writes. Plain vs.
 * damaged vs. renamed vs. enchanted differ in their patch regardless of what the prototype defaults
 * contain, so the identity assertions mean precisely what they say.
 * <p>
 * What is <em>not</em> covered here as a consequence: anything that depends on a vanilla default
 * value, such as {@code getMaxStackSize()}. No test in this suite reads one.
 */
public final class BootstrapMinecraftExtension implements BeforeAllCallback {

    private static volatile boolean bootstrapped;

    @Override
    public void beforeAll(ExtensionContext context) {
        ensureBootstrapped();
    }

    static synchronized void ensureBootstrapped() {
        if (bootstrapped) {
            return;
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        bindEmptyItemComponents();
        bootstrapped = true;
    }

    private static void bindEmptyItemComponents() {
        for (Holder.Reference<net.minecraft.world.item.Item> holder
                : BuiltInRegistries.ITEM.listElements().toList()) {
            if (!hasBoundComponents(holder)) {
                holder.bindComponents(DataComponentMap.EMPTY);
            }
        }
    }

    private static boolean hasBoundComponents(Holder.Reference<?> holder) {
        try {
            holder.components();
            return true;
        } catch (NullPointerException unbound) {
            return false;
        }
    }
}
