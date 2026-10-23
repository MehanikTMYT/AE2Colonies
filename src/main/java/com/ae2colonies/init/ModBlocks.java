package com.ae2colonies.init;

import com.ae2colonies.AE2Colonies;
import com.ae2colonies.block.ColonyTerminalBlock;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.block.Block;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

public class ModBlocks {
    // PORT(26.1): Blocks register so that block properties carry their id (setId)
    public static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(AE2Colonies.MOD_ID);

    public static final DeferredHolder<Block, ColonyTerminalBlock> COLONY_TERMINAL = BLOCKS.registerBlock(
            "colony_terminal",
            ColonyTerminalBlock::new
    );

    public static final DeferredHolder<Block, com.ae2colonies.block.MEArchitectsCutterBlock> ME_ARCHITECTS_CUTTER = BLOCKS.registerBlock(
            "me_architects_cutter",
            com.ae2colonies.block.MEArchitectsCutterBlock::new
    );

    public static void register(IEventBus bus) {
        BLOCKS.register(bus);
    }
}
