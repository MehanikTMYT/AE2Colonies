package com.ae2colonies.init;

import com.ae2colonies.AE2Colonies;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

public class ModItems {
    // PORT(26.1): Items register so that item properties carry their id (setId)
    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(AE2Colonies.MOD_ID);

    public static final DeferredHolder<Item, BlockItem> COLONY_TERMINAL = ITEMS.registerSimpleBlockItem("colony_terminal", ModBlocks.COLONY_TERMINAL);

    public static final DeferredHolder<Item, BlockItem> ME_ARCHITECTS_CUTTER = ITEMS.registerSimpleBlockItem("me_architects_cutter", ModBlocks.ME_ARCHITECTS_CUTTER);

    public static void register(IEventBus bus) {
        ITEMS.register(bus);
    }
}
