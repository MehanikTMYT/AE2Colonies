package com.ae2colonies.mixin;

import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.MEStorage;
import com.ae2colonies.ae2.AE2IntegrationHelper;
import com.ae2colonies.blockentity.ColonyTerminalBlockEntity;
import com.ae2colonies.colony.WarehouseMEBridge;
import com.minecolonies.api.colony.ICitizenData;
import com.minecolonies.api.colony.buildings.IBuilding;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.crafting.ItemStorage;
import com.minecolonies.api.entity.citizen.citizenhandlers.ICitizenFoodHandler;
import com.minecolonies.api.items.IMinecoloniesFoodItem;
import com.minecolonies.api.util.FoodUtils;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.Map;
import java.util.Set;

@Mixin(value = FoodUtils.class, remap = false)
public abstract class FoodUtilsMixin {

    @Inject(
            method = "checkForFoodInBuilding(Lcom/minecolonies/api/colony/ICitizenData;Ljava/util/Set;Lcom/minecolonies/api/colony/buildings/IBuilding;)Lcom/minecolonies/api/crafting/ItemStorage;",
            at = @At("RETURN"),
            cancellable = true
    )
    private static void onCheckForFoodInBuilding(
            ICitizenData citizenData,
            Set<ItemStorage> menu,
            IBuilding building,
            CallbackInfoReturnable<ItemStorage> cir
    ) {
        if (cir.getReturnValue() != null || citizenData == null || !(building instanceof IWareHouse warehouse)) {
            return;
        }

        List<ColonyTerminalBlockEntity> terminals = WarehouseMEBridge.getTerminalsForWarehouse(warehouse);
        if (terminals.isEmpty()) {
            return;
        }

        ICitizenFoodHandler foodHandler = citizenData.getCitizenFoodHandler();
        ItemStorage bestStorage = null;
        int bestScore = Integer.MAX_VALUE;

        for (ColonyTerminalBlockEntity terminal : terminals) {
            if (!terminal.isTerminalOnline() || !terminal.isAllowWithdraw() || terminal.getGrid() == null) {
                continue;
            }
            MEStorage meStorage = AE2IntegrationHelper.getStorage(terminal.getGrid());
            if (meStorage == null) {
                continue;
            }

            KeyCounter counter = new KeyCounter();
            meStorage.getAvailableStacks(counter);

            for (Map.Entry<AEKey, Long> entry : counter) {
                if (entry.getKey() instanceof AEItemKey itemKey && entry.getValue() > 0) {
                    ItemStack stack = itemKey.toStack(1);
                    ItemStorage candidateStorage = new ItemStorage(stack);
                    if (menu != null && !menu.isEmpty() && !menu.contains(candidateStorage)) {
                        continue;
                    }
                    if (!FoodUtils.canEat(stack, citizenData.getHomeBuilding(), citizenData.getWorkBuilding())) {
                        continue;
                    }
                    int localScore = foodHandler != null
                            ? foodHandler.checkLastEaten(stack.getItem()) * (stack.getItem() instanceof IMinecoloniesFoodItem ? 1 : 2)
                            : 0;
                    if (localScore < bestScore) {
                        bestScore = localScore;
                        bestStorage = candidateStorage;
                    }
                }
            }
        }

        if (bestStorage != null) {
            cir.setReturnValue(bestStorage);
        }
    }
}
