package com.ae2colonies.mixin;

import com.minecolonies.api.colony.buildings.IBuilding;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.colony.requestsystem.data.IRequestSystemDeliveryManJobDataStore;
import com.minecolonies.api.colony.requestsystem.request.IRequest;
import com.minecolonies.api.colony.requestsystem.requestable.deliveryman.Delivery;
import com.minecolonies.api.colony.requestsystem.requestable.deliveryman.IDeliverymanRequestable;
import com.minecolonies.api.colony.requestsystem.token.IToken;
import com.minecolonies.api.entity.ai.statemachine.states.AIWorkerState;
import com.minecolonies.api.entity.ai.statemachine.states.IAIState;
import com.minecolonies.api.entity.citizen.AbstractEntityCitizen;
import com.minecolonies.api.util.InventoryUtils;
import com.minecolonies.core.colony.buildings.modules.BuildingModules;
import com.minecolonies.core.colony.buildings.modules.WarehouseRequestQueueModule;
import com.minecolonies.core.colony.jobs.JobDeliveryman;
import com.minecolonies.core.colony.requestsystem.requests.StandardRequests;
import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;

/**
 * Compatibility Mixin for AdvancedColonies' {@code DeliverymanLogisticsOptimizer}.
 * Ensures courier delivery batching and pickup chaining work seamlessly with AE2Colonies
 * and newer MineColonies 1.21.1 builds where {@code JobDeliveryman#hasSameDestinationDelivery}
 * and {@code JobDeliveryman#addRequest} were removed.
 */
@Mixin(targets = "com.advancedcolonies.workers.deliveryman.DeliverymanLogisticsOptimizer", remap = false)
public abstract class AdvancedColoniesDeliverymanMixin {

    private static Method getDataStoreMethod;
    private static Method getEffectiveSkillMethod;

    @Nullable
    private static IRequestSystemDeliveryManJobDataStore getDataStore(JobDeliveryman job) {
        try {
            if (getDataStoreMethod == null) {
                getDataStoreMethod = JobDeliveryman.class.getDeclaredMethod("getDataStore");
                getDataStoreMethod.setAccessible(true);
            }
            return (IRequestSystemDeliveryManJobDataStore) getDataStoreMethod.invoke(job);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isEnhancedDeliverymanEnabled() {
        try {
            if (getEffectiveSkillMethod == null) {
                Class<?> clazz = Class.forName("com.advancedcolonies.workers.deliveryman.DeliverymanLogisticsOptimizer");
                getEffectiveSkillMethod = clazz.getDeclaredMethod("getEffectiveParallelDeliverySkillLevel", int.class);
            }
            int res = (int) getEffectiveSkillMethod.invoke(null, 0);
            return res > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean haveSameSourceAndDest(
            IWareHouse warehouse,
            Delivery first,
            Delivery second
    ) {
        if (first == null || second == null
                || first.getTarget() == null || second.getTarget() == null
                || first.getStart() == null || second.getStart() == null) {
            return false;
        }
        if (!first.getTarget().equals(second.getTarget())) {
            return false;
        }
        if (first.getStart().equals(second.getStart())) {
            return true;
        }
        BlockPos startA = first.getStart().getInDimensionLocation();
        BlockPos startB = second.getStart().getInDimensionLocation();
        return warehouse.hasContainerPosition(startA) && warehouse.hasContainerPosition(startB);
    }

    @Inject(
            method = "pullAdditionalBatchRequests",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private static void ae2colonies$onPullAdditionalBatchRequests(JobDeliveryman job, CallbackInfo ci) {
        ci.cancel();
        if (job == null || !isEnhancedDeliverymanEnabled()) {
            return;
        }

        IRequestSystemDeliveryManJobDataStore dataStore = getDataStore(job);
        if (dataStore == null) {
            return;
        }

        // Only pull additional requests before pickup starts (when ongoingDeliveries is empty)
        if (dataStore.getOngoingDeliveries() != null && !dataStore.getOngoingDeliveries().isEmpty()) {
            return;
        }

        LinkedList<IToken<?>> currentQueue = dataStore.getQueue();
        if (currentQueue == null || currentQueue.isEmpty()) {
            return;
        }

        IWareHouse warehouse = job.findWareHouse();
        if (warehouse == null) {
            return;
        }

        WarehouseRequestQueueModule queueModule = warehouse.getModule(BuildingModules.WAREHOUSE_REQUEST_QUEUE);
        if (queueModule == null || queueModule.getMutableRequestList().isEmpty()) {
            return;
        }

        IToken<?> firstToken = currentQueue.getFirst();
        IRequest<?> firstReq = job.getColony().getRequestManager().getRequestForToken(firstToken);
        if (!(firstReq instanceof StandardRequests.DeliveryRequest)
                || !(firstReq.getRequest() instanceof Delivery firstDelivery)) {
            return;
        }

        int count = currentQueue.size();
        List<IToken<?>> toRemove = new ArrayList<>();
        for (IToken<?> candidateToken : queueModule.getMutableRequestList()) {
            if (count >= 12) {
                break;
            }
            if (currentQueue.contains(candidateToken)) {
                toRemove.add(candidateToken);
                continue;
            }
            IRequest<?> localRequest = job.getColony().getRequestManager().getRequestForToken(candidateToken);
            if (localRequest instanceof StandardRequests.DeliveryRequest
                    && localRequest.getRequest() instanceof Delivery candidateDelivery
                    && haveSameSourceAndDest(warehouse, firstDelivery, candidateDelivery)) {
                currentQueue.add(candidateToken);
                toRemove.add(candidateToken);
                count++;
            }
        }

        if (!toRemove.isEmpty()) {
            queueModule.getMutableRequestList().removeAll(toRemove);
            queueModule.markDirty();
            if (job.getCitizen() != null && job.getCitizen().getWorkBuilding() != null) {
                job.getCitizen().getWorkBuilding().markDirty();
            }
        }
    }

    @Inject(
            method = "tryChainNextPickup",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private static void ae2colonies$onTryChainNextPickup(
            JobDeliveryman job,
            AbstractEntityCitizen worker,
            boolean full,
            CallbackInfoReturnable<IAIState> cir
    ) {
        cir.setReturnValue(null);
        if (job == null || worker == null || full || !isEnhancedDeliverymanEnabled()) {
            return;
        }

        if (InventoryUtils.openSlotCount(worker.getInventoryCitizen()) <= 1) {
            return;
        }

        IRequest<? extends IDeliverymanRequestable> nextQueued = job.getCurrentTask();
        if (nextQueued instanceof StandardRequests.PickupRequest) {
            cir.setReturnValue(AIWorkerState.PICKUP);
            return;
        }

        if (nextQueued == null) {
            IBuilding warehouse = job.findWareHouse();
            if (warehouse != null) {
                WarehouseRequestQueueModule queueModule = warehouse.getModule(BuildingModules.WAREHOUSE_REQUEST_QUEUE);
                if (queueModule != null && !queueModule.getMutableRequestList().isEmpty()) {
                    BlockPos workerPos = worker.blockPosition();
                    IToken<?> bestPickupToken = null;
                    double bestDistSq = Double.MAX_VALUE;

                    for (IToken<?> token : queueModule.getMutableRequestList()) {
                        IRequest<?> req = job.getColony().getRequestManager().getRequestForToken(token);
                        if (req instanceof StandardRequests.PickupRequest
                                && req.getRequester() != null
                                && req.getRequester().getLocation() != null) {
                            BlockPos targetPos = req.getRequester().getLocation().getInDimensionLocation();
                            double distSq = workerPos.distSqr(targetPos);
                            if (distSq < bestDistSq) {
                                bestDistSq = distSq;
                                bestPickupToken = token;
                            }
                        }
                    }

                    if (bestPickupToken != null) {
                        IRequestSystemDeliveryManJobDataStore dataStore = getDataStore(job);
                        if (dataStore != null && dataStore.getQueue() != null) {
                            dataStore.getQueue().addFirst(bestPickupToken);
                            queueModule.getMutableRequestList().remove(bestPickupToken);
                            queueModule.markDirty();
                            if (job.getCitizen() != null && job.getCitizen().getWorkBuilding() != null) {
                                job.getCitizen().getWorkBuilding().markDirty();
                            }
                            cir.setReturnValue(AIWorkerState.PICKUP);
                            return;
                        }
                    }
                }
            }
        }

        if (!worker.getInventoryCitizen().isEmpty()) {
            cir.setReturnValue(AIWorkerState.DUMPING);
        }
    }
}
