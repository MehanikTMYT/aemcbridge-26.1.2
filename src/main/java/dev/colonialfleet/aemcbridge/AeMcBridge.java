/*
 * AE2 MineColonies Bridge
 * Copyright (c) 2026 Colonial & AE Fleet
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Lesser General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 *
 * Clean-room implementation.
 */
package dev.colonialfleet.aemcbridge;

import appeng.api.AECapabilities;

import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.material.MapColor;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;

/**
 * Mod entrypoint.
 * <p>
 * One block, one block entity, one item. The whole registration surface of Round 19 fits on a screen,
 * which is the point: everything else the bridge does is expressed against APIs that already exist.
 */
@Mod(AeMcBridge.MOD_ID)
public class AeMcBridge {

    public static final String MOD_ID = "aemcbridge";

    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MOD_ID);
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(MOD_ID);
    private static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, MOD_ID);

    public static final DeferredHolder<Block, BridgeBlock> BRIDGE_BLOCK = BLOCKS.register("colony_bridge",
            key -> new BridgeBlock(BlockBehaviour.Properties.of()
                    .mapColor(MapColor.METAL)
                    .strength(2.2f)
                    .sound(SoundType.METAL)
                    .setId(ResourceKey.create(Registries.BLOCK, key))));

    public static final DeferredHolder<Item, BlockItem> BRIDGE_ITEM = ITEMS.register("colony_bridge",
            key -> new BlockItem(BRIDGE_BLOCK.get(), new Item.Properties()
                    .useBlockDescriptionPrefix()
                    .setId(ResourceKey.create(Registries.ITEM, key))));

    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<BridgeBlockEntity>> BRIDGE_BLOCK_ENTITY =
            BLOCK_ENTITIES.register("colony_bridge",
                    key -> new BlockEntityType<>(BridgeBlockEntity::new, BRIDGE_BLOCK.get()));

    /**
     * The codec for the physical GameTest instances. 26.1.2's test framework is registry-driven, so
     * the instance type has to exist in {@code Registries.TEST_INSTANCE_TYPE} before any test
     * instance referencing it can be registered.
     */
    private static final DeferredRegister<com.mojang.serialization.MapCodec<? extends net.minecraft.gametest.framework.GameTestInstance>> TEST_INSTANCE_TYPES =
            DeferredRegister.create(Registries.TEST_INSTANCE_TYPE, MOD_ID);

    static {
        TEST_INSTANCE_TYPES.register("physical", () -> BridgePhysicalGameTest.CODEC);
    }

    public AeMcBridge(IEventBus modBus) {
        BLOCKS.register(modBus);
        ITEMS.register(modBus);
        BLOCK_ENTITIES.register(modBus);
        TEST_INSTANCE_TYPES.register(modBus);
        modBus.addListener(AeMcBridge::registerCapabilities);
        modBus.addListener(BridgePhysicalGameTest::register);
    }

    /**
     * Publishes the block entity as an AE2 in-world grid node host, which is how adjacent cables
     * discover it. This is the whole of the bridge's AE2 registration: no part model, no menu, no
     * renderer.
     */
    private static void registerCapabilities(RegisterCapabilitiesEvent event) {
        event.registerBlockEntity(AECapabilities.IN_WORLD_GRID_NODE_HOST, BRIDGE_BLOCK_ENTITY.get(),
                (be, context) -> be);
    }

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }
}
