package com.ae2colonies.mixin;

import com.ae2colonies.colony.WarehouseRequestContext;
import com.minecolonies.api.colony.requestsystem.manager.IRequestManager;
import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.requestable.IDeliverable;
import com.minecolonies.api.colony.requestsystem.token.IToken;
import com.minecolonies.core.colony.requestsystem.resolvers.core.AbstractWarehouseRequestResolver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

@Mixin(value = AbstractWarehouseRequestResolver.class, remap = false)
public abstract class AbstractWarehouseRequestResolverMixin {

    @Inject(
            method = "canResolveRequest",
            at = @At("HEAD"),
            cancellable = true
    )
    private void onCanResolveRequestHead(
            IRequestManager manager,
            IRequest<? extends IDeliverable> requestToCheck,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (requestToCheck != null && manager != null && manager.getColony() != null
                && manager.getColony().getServerBuildingManager() != null) {
            if (isWarehouseRequester(manager, requestToCheck)) {
                cir.setReturnValue(false);
                return;
            }
            // Prevent infinite delegation loops if an ancestor request from the Warehouse
            // was already asking for the exact same deliverable item.
            IToken<?> parentToken = requestToCheck.getParent();
            int depth = 0;
            while (parentToken != null && depth++ < 16) {
                try {
                    IRequest<?> parentReq = manager.getRequestForToken(parentToken);
                    if (parentReq == null) {
                        break;
                    }
                    if (isWarehouseRequester(manager, parentReq) && requestsSameItem(parentReq, requestToCheck)) {
                        cir.setReturnValue(false);
                        return;
                    }
                    parentToken = parentReq.getParent();
                } catch (Exception ignored) {
                    break;
                }
            }
        }
        WarehouseRequestContext.setCurrentRequest(requestToCheck);
    }

    private static boolean isWarehouseRequester(IRequestManager manager, IRequest<?> req) {
        if (req == null || req.getRequester() == null) {
            return false;
        }
        if (req.getRequester() instanceof AbstractWarehouseRequestResolver) {
            return true;
        }
        if (req.getRequester().getLocation() != null && manager.getColony() != null
                && manager.getColony().getServerBuildingManager() != null) {
            com.minecolonies.api.colony.buildings.IBuilding building =
                    manager.getColony().getServerBuildingManager().getBuilding(
                            req.getRequester().getLocation().getInDimensionLocation());
            return building instanceof com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
        }
        return false;
    }

    private static boolean requestsSameItem(IRequest<?> a, IRequest<? extends IDeliverable> b) {
        if (a == null || b == null || !(a.getRequest() instanceof IDeliverable delivA)) {
            return false;
        }
        IDeliverable delivB = b.getRequest();
        List<net.minecraft.world.item.ItemStack> stacksB = (delivB instanceof com.minecolonies.api.colony.requestsystem.requestable.IConcreteDeliverable concB)
                ? concB.getRequestedItems()
                : b.getDisplayStacks();
        if (stacksB == null) {
            return false;
        }
        for (net.minecraft.world.item.ItemStack sb : stacksB) {
            if (!sb.isEmpty() && delivA.matches(sb)) {
                return true;
            }
        }
        return false;
    }

    @Inject(
            method = "canResolveRequest",
            at = @At("RETURN")
    )
    private void onCanResolveRequestReturn(
            IRequestManager manager,
            IRequest<? extends IDeliverable> requestToCheck,
            CallbackInfoReturnable<Boolean> cir
    ) {
        WarehouseRequestContext.clear();
    }

    @Inject(
            method = "attemptResolveRequest",
            at = @At("HEAD"),
            cancellable = true
    )
    private void onAttemptResolveRequestHead(
            IRequestManager manager,
            IRequest<? extends IDeliverable> request,
            CallbackInfoReturnable<List<IToken<?>>> cir
    ) {
        List<IToken<?>> delegatedChildren = tryCreateColonyCrafterSubRequests(manager, request);
        if (delegatedChildren != null && !delegatedChildren.isEmpty()) {
            WarehouseRequestContext.clear();
            cir.setReturnValue(delegatedChildren);
            return;
        }
        WarehouseRequestContext.setCurrentRequest(request);
        WarehouseRequestContext.setInAttemptResolve(true);
    }

    private List<IToken<?>> tryCreateColonyCrafterSubRequests(
            IRequestManager manager,
            IRequest<? extends IDeliverable> request
    ) {
        if (manager == null || request == null || manager.getColony() == null
                || manager.getColony().getWorld() == null || manager.getColony().getWorld().isClientSide()
                || manager.getColony().getServerBuildingManager() == null) {
            return null;
        }

        com.minecolonies.api.colony.IColony colony = manager.getColony();
        IDeliverable deliverable = request.getRequest();
        int requestedCount = deliverable.getCount();
        int minCount = deliverable.getMinimumCount();

        List<net.minecraft.world.item.ItemStack> reqCandidates =
                (deliverable instanceof com.minecolonies.api.colony.requestsystem.requestable.IConcreteDeliverable concrete)
                        ? concrete.getRequestedItems()
                        : request.getDisplayStacks();

        int directAvailable = 0;
        List<com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse> warehouses =
                colony.getServerBuildingManager().getWareHouses();
        if (warehouses == null || warehouses.isEmpty()) {
            return null;
        }

        for (com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse wh : warehouses) {
            if (wh.getItemHandlerCap() != null) {
                for (int slot = 0; slot < wh.getItemHandlerCap().getSlots(); slot++) {
                    net.minecraft.world.item.ItemStack s = wh.getItemHandlerCap().getStackInSlot(slot);
                    if (!s.isEmpty() && deliverable.matches(s)) {
                        directAvailable += s.getCount();
                    }
                }
            }
            for (com.ae2colonies.blockentity.ColonyTerminalBlockEntity terminal :
                    com.ae2colonies.colony.WarehouseMEBridge.getTerminalsForWarehouse(wh)) {
                if (!terminal.isTerminalOnline()) {
                    continue;
                }
                if (terminal.isAllowWithdraw()) {
                    directAvailable += com.ae2colonies.ae2.AE2IntegrationHelper.getAvailableCount(
                            terminal.getGrid(), deliverable::matches);
                }
                if (directAvailable >= requestedCount || directAvailable >= minCount) {
                    return null;
                }
                if (terminal.isAllowAutocraft() && terminal.getGrid() != null) {
                    int needed = requestedCount - directAvailable;
                    boolean hasCpus = !terminal.getGrid().getCraftingService().getCpus().isEmpty();
                    if (reqCandidates != null) {
                        for (net.minecraft.world.item.ItemStack reqStack : reqCandidates) {
                            if (reqStack.isEmpty() || !deliverable.matches(reqStack)) {
                                continue;
                            }
                            if (com.ae2colonies.domum.DomumOrnamentumHelper.isDOBlock(reqStack)) {
                                if (terminal.canSynthesizeDOBlockWithoutDelegation(reqStack, needed)) {
                                    return null; // Can synthesize directly in AE2 without colony delegation
                                }
                            } else if (hasCpus && !terminal.isCraftingFailedRecently(reqStack)) {
                                if ((terminal.isCrafting(reqStack) && !terminal.getDelegationCoordinator().isDelegating(reqStack))
                                        || com.ae2colonies.ae2.AE2IntegrationHelper.canCraft(terminal.getGrid(), reqStack, needed)) {
                                    return null; // Can craft directly in AE2 without colony delegation
                                }
                            }
                        }
                    }
                    if (hasCpus) {
                        for (appeng.api.stacks.AEKey key : terminal.getGrid().getCraftingService().getCraftables(k -> k instanceof appeng.api.stacks.AEItemKey)) {
                            if (key instanceof appeng.api.stacks.AEItemKey itemKey) {
                                net.minecraft.world.item.ItemStack candidate = itemKey.toStack(1);
                                if (!terminal.isCraftingFailedRecently(candidate) && deliverable.matches(candidate)) {
                                    if ((terminal.isCrafting(candidate) && !terminal.getDelegationCoordinator().isDelegating(candidate))
                                            || com.ae2colonies.ae2.AE2IntegrationHelper.canCraft(terminal.getGrid(), candidate, needed)) {
                                        return null;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (directAvailable >= requestedCount || directAvailable >= minCount) {
            return null;
        }

        int needed = requestedCount - directAvailable;
        for (com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse wh : warehouses) {
            for (com.ae2colonies.blockentity.ColonyTerminalBlockEntity terminal :
                    com.ae2colonies.colony.WarehouseMEBridge.getTerminalsForWarehouse(wh)) {
                if (!terminal.isTerminalOnline() || !terminal.isAllowAutocraft() || terminal.getGrid() == null) {
                    continue;
                }
                List<net.minecraft.world.item.ItemStack> candidatesToTry = new java.util.ArrayList<>();
                if (reqCandidates != null) {
                    for (net.minecraft.world.item.ItemStack reqStack : reqCandidates) {
                        if (!reqStack.isEmpty() && deliverable.matches(reqStack)) {
                            candidatesToTry.add(reqStack);
                        }
                    }
                }
                if (!terminal.getGrid().getCraftingService().getCpus().isEmpty()) {
                    for (appeng.api.stacks.AEKey key : terminal.getGrid().getCraftingService().getCraftables(k -> k instanceof appeng.api.stacks.AEItemKey)) {
                        if (key instanceof appeng.api.stacks.AEItemKey itemKey) {
                            net.minecraft.world.item.ItemStack candidate = itemKey.toStack(1);
                            if (deliverable.matches(candidate)) {
                                candidatesToTry.add(candidate);
                            }
                        }
                    }
                }

                for (net.minecraft.world.item.ItemStack reqStack : candidatesToTry) {
                    List<net.minecraft.world.item.ItemStack> missing =
                            terminal.getDelegationCoordinator().getDelegatableMissingIngredients(reqStack, needed);
                    if (!missing.isEmpty()) {
                        boolean allCraftableByColonyWorkers = true;
                        for (net.minecraft.world.item.ItemStack ing : missing) {
                            if (!com.ae2colonies.subrequest.DelegatedCraftingCoordinator.canColonyCraftIngredient(colony, ing)) {
                                allCraftableByColonyWorkers = false;
                                break;
                            }
                        }
                        if (allCraftableByColonyWorkers) {
                            List<IToken<?>> childTokens = new java.util.ArrayList<>();
                            com.minecolonies.api.colony.requestsystem.resolver.IRequestResolver<?> selfResolver =
                                    (com.minecolonies.api.colony.requestsystem.resolver.IRequestResolver<?>) (Object) this;
                            for (net.minecraft.world.item.ItemStack ing : missing) {
                                com.minecolonies.api.colony.requestsystem.requestable.Stack stackReq =
                                        new com.minecolonies.api.colony.requestsystem.requestable.Stack(ing);
                                IToken<?> childToken = manager.createRequest(selfResolver, stackReq);
                                if (childToken != null) {
                                    childTokens.add(childToken);
                                }
                            }
                            if (!childTokens.isEmpty()) {
                                com.ae2colonies.AE2Colonies.LOGGER.info(
                                        "Created {} native colony sub-request(s) for {} x{} via Warehouse resolver",
                                        childTokens.size(), reqStack, needed);
                                return childTokens;
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    @Inject(
            method = "attemptResolveRequest",
            at = @At("RETURN")
    )
    private void onAttemptResolveRequestReturn(
            IRequestManager manager,
            IRequest<? extends IDeliverable> request,
            CallbackInfoReturnable<List<IToken<?>>> cir
    ) {
        WarehouseRequestContext.clear();
    }

    @Inject(
            method = "getFollowupRequestForCompletion",
            at = @At("HEAD")
    )
    private void onGetFollowupRequestHead(
            IRequestManager manager,
            IRequest<? extends IDeliverable> completedRequest,
            CallbackInfoReturnable<List<IRequest<?>>> cir
    ) {
        WarehouseRequestContext.setCurrentRequest(completedRequest);
        WarehouseRequestContext.setInAttemptResolve(false);
    }

    @Inject(
            method = "getFollowupRequestForCompletion",
            at = @At("RETURN")
    )
    private void onGetFollowupRequestReturn(
            IRequestManager manager,
            IRequest<? extends IDeliverable> completedRequest,
            CallbackInfoReturnable<List<IRequest<?>>> cir
    ) {
        WarehouseRequestContext.clear();
    }
}
