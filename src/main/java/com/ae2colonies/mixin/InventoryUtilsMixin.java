package com.ae2colonies.mixin;

import com.ae2colonies.AE2Colonies;
import com.ae2colonies.ae2.AE2IntegrationHelper;
import com.ae2colonies.blockentity.ColonyTerminalBlockEntity;
import com.ae2colonies.colony.WarehouseMEBridge;
import com.minecolonies.api.colony.buildings.ICommonBuilding;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.crafting.ItemStorage;
import com.minecolonies.api.util.InventoryUtils;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.function.Predicate;

@Mixin(value = InventoryUtils.class, remap = false)
public abstract class InventoryUtilsMixin {

    @Inject(
            method = "hasBuildingEnoughElseCount(Lcom/minecolonies/api/colony/buildings/ICommonBuilding;Lcom/minecolonies/api/crafting/ItemStorage;I)I",
            at = @At("RETURN"),
            cancellable = true
    )
    private static void onHasBuildingEnoughElseCountStorage(
            ICommonBuilding provider,
            ItemStorage stack,
            int count,
            CallbackInfoReturnable<Integer> cir
    ) {
        int current = cir.getReturnValue();
        if (current >= count) {
            return;
        }

        if (provider instanceof IWareHouse warehouse) {
            List<ColonyTerminalBlockEntity> terminals = WarehouseMEBridge.getTerminalsForWarehouse(warehouse);
            if (terminals.isEmpty()) {
                return;
            }

            ItemStack is = stack.getItemStack();
            if (is.isEmpty()) {
                return;
            }

            boolean matchNBT = !stack.ignoreNBT();
            int total = current;
            boolean hasActiveRequest = com.ae2colonies.colony.WarehouseRequestContext.getCurrentRequest() != null;

            for (ColonyTerminalBlockEntity terminal : terminals) {
                if (!terminal.isTerminalOnline()) {
                    continue;
                }

                if (terminal.isAllowWithdraw()) {
                    int ae2Count = AE2IntegrationHelper.getAvailableCount(terminal.getGrid(), is, matchNBT);
                    if (ae2Count > 0) {
                        total += ae2Count;
                        AE2Colonies.LOGGER.debug("InventoryUtilsMixin(Storage): AE2 has {} of {} (total now {})", ae2Count, is, total);
                    }
                    if (total >= count) {
                        cir.setReturnValue(total);
                        return;
                    }
                }

                if (terminal.isAllowAutocraft() && !terminal.isCraftingFailedRecently(is)) {
                    int needed = count - total;
                    if (needed > 0) {
                        if (terminal.isCrafting(is)
                                || (hasActiveRequest && (terminal.canSynthesizeDOBlock(is, needed)
                                        || AE2IntegrationHelper.canCraft(terminal.getGrid(), is, needed)
                                        || terminal.getDelegationCoordinator().canDelegate(is, needed)))) {
                            total += needed;
                            AE2Colonies.LOGGER.debug("InventoryUtilsMixin(Storage): AE2 can craft {} (total now {})", is, total);
                            cir.setReturnValue(total);
                            return;
                        }
                    }
                }
            }

            if (total > current) {
                cir.setReturnValue(total);
            }
        }
    }

    @Inject(
            method = "hasBuildingEnoughElseCount(Lcom/minecolonies/api/colony/buildings/ICommonBuilding;Ljava/util/function/Predicate;I)I",
            at = @At("RETURN"),
            cancellable = true
    )
    private static void onHasBuildingEnoughElseCountPredicate(
            ICommonBuilding provider,
            Predicate<ItemStack> stackPredicate,
            int count,
            CallbackInfoReturnable<Integer> cir
    ) {
        int current = cir.getReturnValue();
        if (current >= count) {
            return;
        }

        if (provider instanceof IWareHouse warehouse) {
            List<ColonyTerminalBlockEntity> terminals = WarehouseMEBridge.getTerminalsForWarehouse(warehouse);
            if (terminals.isEmpty()) {
                return;
            }

            int total = current;

            for (ColonyTerminalBlockEntity terminal : terminals) {
                if (!terminal.isTerminalOnline()) {
                    continue;
                }

                if (terminal.isAllowWithdraw()) {
                    int ae2Count = AE2IntegrationHelper.getAvailableCount(terminal.getGrid(), stackPredicate);
                    if (ae2Count > 0) {
                        total += ae2Count;
                        AE2Colonies.LOGGER.debug("InventoryUtilsMixin(Predicate): AE2 has {} matching items (total now {})", ae2Count, total);
                    }
                    if (total >= count) {
                        cir.setReturnValue(total);
                        return;
                    }
                }

                if (terminal.isAllowAutocraft() && terminal.getGrid() != null) {
                    int needed = count - total;
                    if (needed > 0) {
                        com.minecolonies.api.colony.requestsystem.request.IRequest<? extends com.minecolonies.api.colony.requestsystem.requestable.IDeliverable> activeReq =
                                com.ae2colonies.colony.WarehouseRequestContext.getCurrentRequest();
                        if (activeReq != null) {
                            java.util.List<ItemStack> reqStacks = new java.util.ArrayList<>();
                            if (activeReq.getRequest() instanceof com.minecolonies.api.colony.requestsystem.requestable.IConcreteDeliverable concrete) {
                                reqStacks.addAll(concrete.getRequestedItems());
                            }
                            if (reqStacks.isEmpty() && activeReq.getDisplayStacks() != null) {
                                reqStacks.addAll(activeReq.getDisplayStacks());
                            }
                            for (ItemStack reqStack : reqStacks) {
                                if (!reqStack.isEmpty() && stackPredicate.test(reqStack)
                                        && com.ae2colonies.domum.DomumOrnamentumHelper.isDOBlock(reqStack)) {
                                    if (terminal.canSynthesizeDOBlock(reqStack, needed)) {
                                        total += needed;
                                        cir.setReturnValue(total);
                                        return;
                                    }
                                }
                            }
                        }

                        if (terminal.getGrid().getCraftingService().getCpus().isEmpty()) {
                            continue;
                        }
                        for (appeng.api.stacks.AEKey key : terminal.getGrid().getCraftingService().getCraftables(k -> k instanceof appeng.api.stacks.AEItemKey)) {
                            if (key instanceof appeng.api.stacks.AEItemKey itemKey) {
                                ItemStack candidate = itemKey.toStack(1);
                                if (stackPredicate.test(candidate)) {
                                    if (terminal.isCraftingFailedRecently(candidate)) {
                                        continue;
                                    }
                                    if (terminal.isCrafting(candidate)
                                            || (activeReq != null && (AE2IntegrationHelper.canCraft(terminal.getGrid(), candidate, needed)
                                                    || terminal.getDelegationCoordinator().canDelegate(candidate, needed)))) {
                                        total += needed;
                                        AE2Colonies.LOGGER.debug("InventoryUtilsMixin(Predicate): AE2 can craft {} (total now {})", candidate, total);
                                        cir.setReturnValue(total);
                                        return;
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (total > current) {
                cir.setReturnValue(total);
            }
        }
    }

    @Inject(
            method = "getCountFromBuilding(Lcom/minecolonies/api/colony/buildings/IBuilding;Lcom/minecolonies/api/crafting/ItemStorage;)I",
            at = @At("RETURN"),
            cancellable = true
    )
    private static void onGetCountFromBuilding(
            com.minecolonies.api.colony.buildings.IBuilding building,
            ItemStorage storage,
            CallbackInfoReturnable<Integer> cir
    ) {
        if (building instanceof IWareHouse warehouse && storage != null && !storage.getItemStack().isEmpty()) {
            List<ColonyTerminalBlockEntity> terminals = WarehouseMEBridge.getTerminalsForWarehouse(warehouse);
            if (terminals.isEmpty()) {
                return;
            }
            ItemStack is = storage.getItemStack();
            boolean matchNBT = !storage.ignoreNBT();
            int total = cir.getReturnValue();
            for (ColonyTerminalBlockEntity terminal : terminals) {
                if (terminal.isTerminalOnline() && terminal.isAllowWithdraw()) {
                    total += AE2IntegrationHelper.getAvailableCount(terminal.getGrid(), is, matchNBT);
                }
            }
            if (total != cir.getReturnValue()) {
                cir.setReturnValue(total);
            }
        }
    }

    @Inject(
            method = "transferItemStackIntoNextBestSlotInItemHandler(Lcom/minecolonies/api/colony/buildings/IBuilding;Lcom/minecolonies/api/crafting/ItemStorage;ILnet/neoforged/neoforge/items/IItemHandler;)Z",
            at = @At("RETURN"),
            cancellable = true
    )
    private static void onTransferItemStackFromBuilding(
            com.minecolonies.api.colony.buildings.IBuilding building,
            ItemStorage storage,
            int qty,
            net.neoforged.neoforge.items.IItemHandler targetHandler,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (!cir.getReturnValue() && building instanceof IWareHouse warehouse
                && storage != null && !storage.getItemStack().isEmpty() && qty > 0 && targetHandler != null) {
            List<ColonyTerminalBlockEntity> terminals = WarehouseMEBridge.getTerminalsForWarehouse(warehouse);
            if (terminals.isEmpty()) {
                return;
            }
            boolean matchNBT = !storage.ignoreNBT();
            int remainingNeeded = qty;
            boolean transferredAny = false;
            for (ColonyTerminalBlockEntity terminal : terminals) {
                if (!terminal.isTerminalOnline() || !terminal.isAllowWithdraw()) {
                    continue;
                }
                ItemStack req = storage.getItemStack().copyWithCount(remainingNeeded);
                ItemStack extracted = AE2IntegrationHelper.extractItem(terminal.getGrid(), req, terminal.getActionSource(), matchNBT);
                if (!extracted.isEmpty()) {
                    ItemStack remainder = net.neoforged.neoforge.items.ItemHandlerHelper.insertItemStacked(targetHandler, extracted, false);
                    int insertedCount = extracted.getCount() - remainder.getCount();
                    if (!remainder.isEmpty()) {
                        AE2IntegrationHelper.insertItem(terminal.getGrid(), remainder, terminal.getActionSource());
                    }
                    if (insertedCount > 0) {
                        transferredAny = true;
                        remainingNeeded -= insertedCount;
                        if (remainingNeeded <= 0) {
                            break;
                        }
                    }
                }
            }
            if (transferredAny) {
                cir.setReturnValue(true);
            }
        }
    }

    @Inject(
            method = "addItemStackToItemHandlerWithResult(Lnet/neoforged/neoforge/items/IItemHandler;Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/world/item/ItemStack;",
            at = @At("HEAD"),
            cancellable = true
    )
    private static void onAddItemStackToItemHandlerWithResult(
            net.neoforged.neoforge.items.IItemHandler handler,
            ItemStack itemStack,
            CallbackInfoReturnable<ItemStack> cir
    ) {
        if (handler == null || itemStack == null || itemStack.isEmpty()) {
            return;
        }
        List<ColonyTerminalBlockEntity> terminals = WarehouseMEBridge.getTerminalsForWarehouseItemHandler(handler);
        if (terminals.isEmpty()) {
            return;
        }
        ItemStack remaining = itemStack.copy();
        for (ColonyTerminalBlockEntity terminal : terminals) {
            if (terminal.isTerminalOnline() && terminal.isAllowDeposit()) {
                remaining = AE2IntegrationHelper.insertItem(
                        terminal.getGrid(),
                        remaining,
                        terminal.getActionSource()
                );
                if (remaining.isEmpty()) {
                    AE2Colonies.LOGGER.debug("Inserted delivered item {} directly into AE2 ME storage via Warehouse handler", itemStack);
                    cir.setReturnValue(ItemStack.EMPTY);
                    return;
                }
            }
        }
        if (remaining.getCount() < itemStack.getCount()) {
            itemStack.setCount(remaining.getCount());
        }
    }
}
