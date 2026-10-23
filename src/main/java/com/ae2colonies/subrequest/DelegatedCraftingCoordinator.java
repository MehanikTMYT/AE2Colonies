package com.ae2colonies.subrequest;

import net.minecraft.core.UUIDUtil;
import com.ae2colonies.AE2Colonies;
import com.ae2colonies.ae2.AE2IntegrationHelper;
import com.ae2colonies.blockentity.ColonyTerminalBlockEntity;
import com.ae2colonies.colony.WarehouseMEBridge;
import com.ae2colonies.config.AE2ColoniesConfig;
import com.minecolonies.api.colony.IColony;
import com.minecolonies.api.colony.buildings.workerbuildings.IWareHouse;
import com.minecolonies.api.colony.requestsystem.request.RequestState;
import com.minecolonies.api.colony.requestsystem.token.IToken;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import appeng.api.stacks.AEItemKey;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates delegated crafting requests where missing ingredients are
 * sub-contracted to MineColonies workers via the linked Warehouse.
 */
public class DelegatedCraftingCoordinator {

    private final ColonyTerminalBlockEntity terminal;
    private final Map<UUID, DelegatedJob> activeJobs = new ConcurrentHashMap<>();

    public DelegatedCraftingCoordinator(@NotNull ColonyTerminalBlockEntity terminal) {
        this.terminal = terminal;
    }

    /**
     * Checks if there is already an active delegated job waiting for colony ingredients
     * for this item stack.
     */
    public boolean isDelegating(@NotNull ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        for (DelegatedJob job : activeJobs.values()) {
            // Only report as delegating while actively waiting on the colony.
            // Once in AE2_CRAFTING, AE2's own trackers take over to avoid blocking requestCrafting!
            if ((job.getState() == DelegatedJobState.WAITING_FOR_COLONY || job.getState() == DelegatedJobState.ANALYZING)
                    && ItemStack.isSameItemSameComponents(job.getTargetStack(), stack)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Determines whether AE2 can delegate missing ingredients for the target stack
     * to the colony.
     */
    public boolean canDelegate(@NotNull ItemStack targetStack, int amount) {
        if (!AE2ColoniesConfig.ENABLE_SUB_REQUEST_DELEGATION.get()) {
            return false;
        }

        if (!terminal.isTerminalOnline() || !terminal.isAllowAutocraft() || !terminal.isAllowDeposit()
                || targetStack.isEmpty() || amount <= 0) {
            return false;
        }

        if (terminal.isCraftingFailedRecently(targetStack)) {
            return false;
        }

        long nonTerminalCount = activeJobs.values().stream().filter(j -> !j.getState().isTerminal()).count();
        if (nonTerminalCount >= AE2ColoniesConfig.MAX_CONCURRENT_DELEGATED_JOBS.get()) {
            return false;
        }

        if (isDelegating(targetStack)) {
            return false;
        }

        IWareHouse warehouse = WarehouseMEBridge.getWarehouseForTerminal(terminal);
        if (warehouse == null || warehouse.getColony() == null) {
            return false;
        }

        IColony colony = warehouse.getColony();
        List<ItemStack> missing = AE2IntegrationHelper.findMissingIngredients(
                terminal.getGrid(),
                targetStack,
                amount,
                ing -> canColonyProvideIngredient(colony, ing)
        );
        if (missing.isEmpty()) {
            return false;
        }

        for (ItemStack ingredient : missing) {
            if (!canColonyProvideIngredient(colony, ingredient)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the list of missing ingredients for {@code targetStack} (count {@code amount}) that
     * can be delegated to the colony, supporting both AE2 patterns and Domum Ornamentum blocks.
     */
    @NotNull
    public List<ItemStack> getDelegatableMissingIngredients(@NotNull ItemStack targetStack, int amount) {
        if (!AE2ColoniesConfig.ENABLE_SUB_REQUEST_DELEGATION.get()
                || !terminal.isTerminalOnline() || !terminal.isAllowAutocraft() || !terminal.isAllowDeposit()
                || targetStack.isEmpty() || amount <= 0) {
            return Collections.emptyList();
        }

        IWareHouse warehouse = WarehouseMEBridge.getWarehouseForTerminal(terminal);
        if (warehouse == null || warehouse.getColony() == null || terminal.getGrid() == null) {
            return Collections.emptyList();
        }
        IColony colony = warehouse.getColony();

        if (com.ae2colonies.domum.DomumOrnamentumHelper.isDOBlock(targetStack)) {
            if (terminal.getLevel() == null || !terminal.canSynthesizeDOBlock(targetStack, amount)) {
                return Collections.emptyList();
            }
            com.ae2colonies.domum.DomumOrnamentumHelper.DOMaterialCost cost =
                    com.ae2colonies.domum.DomumOrnamentumHelper.getMaterialCost(terminal.getLevel(), targetStack);
            if (cost == null) {
                return Collections.emptyList();
            }
            int batches = (int) Math.ceil((double) amount / cost.getYield());
            boolean hasCpus = !terminal.getGrid().getCraftingService().getCpus().isEmpty();
            List<ItemStack> result = new ArrayList<>();
            for (ItemStack ingredient : cost.getIngredients()) {
                int needed = batches * ingredient.getCount();
                int available = AE2IntegrationHelper.getAvailableCount(terminal.getGrid(), ingredient, false);
                if (available < needed) {
                    int shortfall = needed - available;
                    if (terminal.isDirectCrafting(ingredient)
                            || (hasCpus && AE2IntegrationHelper.canCraft(terminal.getGrid(), ingredient, shortfall))) {
                        continue;
                    }
                    if (hasCpus && canDelegate(ingredient, shortfall)) {
                        List<ItemStack> subMissing = AE2IntegrationHelper.findMissingIngredients(
                                terminal.getGrid(),
                                ingredient,
                                shortfall,
                                ing -> canColonyProvideIngredient(colony, ing)
                        );
                        result.addAll(subMissing);
                    } else if (canDelegateDirectIngredient(ingredient, shortfall)) {
                        int maxStack = Math.min(ingredient.getMaxStackSize(), 64);
                        int rem = shortfall;
                        while (rem > 0) {
                            int chunk = Math.min(rem, maxStack);
                            result.add(ingredient.copyWithCount(chunk));
                            rem -= chunk;
                        }
                    } else {
                        return Collections.emptyList();
                    }
                }
            }
            return result;
        }

        if (!canDelegate(targetStack, amount)) {
            return Collections.emptyList();
        }
        return AE2IntegrationHelper.findMissingIngredients(
                terminal.getGrid(),
                targetStack,
                amount,
                ing -> canColonyProvideIngredient(colony, ing)
        );
    }

    /**
     * Determines whether a missing raw/base ingredient (e.g. for Domum Ornamentum synthesis
     * when no AE2 pattern exists for that base block) can be requested directly from the colony.
     */
    public boolean canDelegateDirectIngredient(@NotNull ItemStack ingredientStack, int amount) {
        if (!AE2ColoniesConfig.ENABLE_SUB_REQUEST_DELEGATION.get()) {
            return false;
        }

        if (!terminal.isTerminalOnline() || !terminal.isAllowAutocraft() || !terminal.isAllowDeposit()
                || ingredientStack.isEmpty() || amount <= 0) {
            return false;
        }

        if (terminal.isCraftingFailedRecently(ingredientStack)) {
            return false;
        }

        long nonTerminalCount = activeJobs.values().stream().filter(j -> !j.getState().isTerminal()).count();
        if (nonTerminalCount >= AE2ColoniesConfig.MAX_CONCURRENT_DELEGATED_JOBS.get()) {
            return false;
        }

        if (isDelegating(ingredientStack)) {
            return true;
        }

        IWareHouse warehouse = WarehouseMEBridge.getWarehouseForTerminal(terminal);
        if (warehouse == null || warehouse.getColony() == null) {
            return false;
        }

        return canColonyProvideIngredient(warehouse.getColony(), ingredientStack.copyWithCount(Math.min(amount, ingredientStack.getMaxStackSize())));
    }

    /**
     * Checks if any active crafting building in the colony (with at least one assigned worker)
     * has a recipe to craft the requested ingredient via PublicWorkerCraftingRequestResolver.
     */
    public static boolean canColonyCraftIngredient(@NotNull IColony colony, @NotNull ItemStack ingredient) {
        if (ingredient.isEmpty() || colony.getServerBuildingManager() == null) {
            return false;
        }
        for (com.minecolonies.api.colony.buildings.IBuilding building : colony.getServerBuildingManager().getBuildings().values()) {
            if (building instanceof IWareHouse) {
                continue;
            }
            if (building.getBuildingLevel() <= 0 || building.getAllAssignedCitizen().isEmpty()) {
                continue;
            }
            for (com.minecolonies.api.colony.buildings.modules.ICraftingBuildingModule module :
                    building.getModulesByType(com.minecolonies.api.colony.buildings.modules.ICraftingBuildingModule.class)) {
                if (module.getFirstRecipe(stack -> !stack.isEmpty()
                        && com.minecolonies.api.util.ItemStackUtils.compareItemStacksIgnoreStackSize(stack, ingredient)) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Checks if a Cowboy/Herder building in the colony (with an assigned worker) can provide
     * the requested ingredient (such as large_milk_bottle or milk_bucket).
     */
    public static boolean canColonyHerderProvideIngredient(@NotNull IColony colony, @NotNull ItemStack ingredient) {
        if (ingredient.isEmpty() || colony.getServerBuildingManager() == null) {
            return false;
        }
        for (com.minecolonies.api.colony.buildings.IBuilding building : colony.getServerBuildingManager().getBuildings().values()) {
            if (building instanceof com.minecolonies.core.colony.buildings.workerbuildings.BuildingCowboy cowboy) {
                if (cowboy.getBuildingLevel() > 0 && !cowboy.getAllAssignedCitizen().isEmpty()) {
                    try {
                        ItemStack milkOutput = cowboy.getMilkOutputItem();
                        if (!milkOutput.isEmpty()
                                && com.minecolonies.api.util.ItemStackUtils.compareItemStacksIgnoreStackSize(milkOutput, ingredient)) {
                            return true;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return false;
    }

    /**
     * Checks if any building in the colony knows a recipe for (or produces) the given item,
     * regardless of whether a worker is currently assigned.
     */
    public static boolean hasColonyBuildingRecipe(@NotNull IColony colony, @NotNull ItemStack ingredient) {
        if (ingredient.isEmpty() || colony.getServerBuildingManager() == null) {
            return false;
        }
        for (com.minecolonies.api.colony.buildings.IBuilding building : colony.getServerBuildingManager().getBuildings().values()) {
            if (building instanceof IWareHouse) {
                continue;
            }
            for (com.minecolonies.api.colony.buildings.modules.ICraftingBuildingModule module :
                    building.getModulesByType(com.minecolonies.api.colony.buildings.modules.ICraftingBuildingModule.class)) {
                if (module.getFirstRecipe(stack -> !stack.isEmpty()
                        && com.minecolonies.api.util.ItemStackUtils.compareItemStacksIgnoreStackSize(stack, ingredient)) != null) {
                    return true;
                }
            }
            if (building instanceof com.minecolonies.core.colony.buildings.workerbuildings.BuildingCowboy cowboy) {
                try {
                    ItemStack milkOutput = cowboy.getMilkOutputItem();
                    if (!milkOutput.isEmpty()
                            && com.minecolonies.api.util.ItemStackUtils.compareItemStacksIgnoreStackSize(milkOutput, ingredient)) {
                        return true;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return false;
    }

    /**
     * Checks if any non-Warehouse building in the colony has a crafting recipe, herder output,
     * or existing stock to provide the requested ingredient.
     */
    public static boolean canColonyProvideIngredient(@NotNull IColony colony, @NotNull ItemStack ingredient) {
        if (ingredient.isEmpty() || colony.getServerBuildingManager() == null) {
            return false;
        }
        if (canColonyCraftIngredient(colony, ingredient) || canColonyHerderProvideIngredient(colony, ingredient)) {
            return true;
        }
        com.minecolonies.api.crafting.ItemStorage targetStorage = new com.minecolonies.api.crafting.ItemStorage(ingredient);
        for (com.minecolonies.api.colony.buildings.IBuilding building : colony.getServerBuildingManager().getBuildings().values()) {
            if (building instanceof IWareHouse) {
                continue;
            }
            if (com.minecolonies.api.util.InventoryUtils.getCountFromBuilding(building, targetStorage) >= ingredient.getCount()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether a delegated sub-request token has failed, been cancelled, or fallen back
     * to the player/retrying resolver (meaning no colony worker could fulfill it).
     */
    private boolean isSubRequestUnresolvableByColony(@NotNull IColony colony, @NotNull IToken<?> token) {
        try {
            com.minecolonies.api.colony.requestsystem.manager.IRequestManager rm = colony.getRequestManager();
            if (rm == null) {
                return false;
            }
            com.minecolonies.api.colony.requestsystem.request.IRequest<?> req = rm.getRequestForToken(token);
            if (req == null) {
                return false; // Null means already completed and cleaned up
            }
            RequestState state = req.getState();
            if (state == RequestState.FAILED || state == RequestState.CANCELLED || state == RequestState.OVERRULED) {
                return true;
            }
            com.minecolonies.api.colony.requestsystem.resolver.IRequestResolver<?> resolver = rm.getResolverForRequest(token);
            if (resolver instanceof com.minecolonies.api.colony.requestsystem.resolver.player.IPlayerRequestResolver
                    || resolver instanceof com.minecolonies.api.colony.requestsystem.resolver.retrying.IRetryingRequestResolver) {
                // Cowboy/herder outputs (like large_milk_bottle) do not have a PublicWorkerCraftingRequestResolver,
                // so allow the job to wait for the Cowboy to produce and deposit the item.
                if (req.getRequest() instanceof com.minecolonies.api.colony.requestsystem.requestable.IConcreteDeliverable concrete) {
                    for (ItemStack stack : concrete.getRequestedItems()) {
                        if (!stack.isEmpty() && canColonyHerderProvideIngredient(colony, stack)) {
                            return false;
                        }
                    }
                }
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /**
     * Starts a delegated job by creating MineColonies requests on behalf of the Warehouse
     * for all missing ingredients.
     */
    @Nullable
    public DelegatedJob startDelegation(
            @NotNull ItemStack targetStack,
            int amount,
            @NotNull String requesterName,
            long currentTick
    ) {
        if (!canDelegate(targetStack, amount)) {
            return null;
        }

        IWareHouse warehouse = WarehouseMEBridge.getWarehouseForTerminal(terminal);
        if (warehouse == null || warehouse.getColony() == null) {
            return null;
        }

        IColony colony = warehouse.getColony();
        List<ItemStack> missing = AE2IntegrationHelper.findMissingIngredients(
                terminal.getGrid(),
                targetStack,
                amount,
                ing -> canColonyProvideIngredient(colony, ing)
        );
        if (missing.isEmpty()) {
            return null;
        }

        return submitDelegatedJob(warehouse, colony, targetStack, amount, requesterName, currentTick, missing, false);
    }

    /**
     * Starts a direct ingredient delegation job (without requiring an AE2 pattern for the ingredient itself),
     * used when a Domum Ornamentum block requires a base material that is crafted by a colony worker.
     */
    @Nullable
    public DelegatedJob startDirectIngredientDelegation(
            @NotNull ItemStack ingredientStack,
            int amount,
            @NotNull String requesterName,
            long currentTick
    ) {
        if (isDelegating(ingredientStack) || !canDelegateDirectIngredient(ingredientStack, amount)) {
            return null;
        }

        IWareHouse warehouse = WarehouseMEBridge.getWarehouseForTerminal(terminal);
        if (warehouse == null || warehouse.getColony() == null) {
            return null;
        }

        List<ItemStack> missing = new ArrayList<>();
        int maxStack = Math.min(ingredientStack.getMaxStackSize(), 64);
        int remaining = amount;
        while (remaining > 0) {
            int chunk = Math.min(remaining, maxStack);
            missing.add(ingredientStack.copyWithCount(chunk));
            remaining -= chunk;
        }

        return submitDelegatedJob(warehouse, warehouse.getColony(), ingredientStack.copyWithCount(1), amount, requesterName, currentTick, missing, true);
    }

    @Nullable
    private DelegatedJob submitDelegatedJob(
            @NotNull IWareHouse warehouse,
            @NotNull IColony colony,
            @NotNull ItemStack targetStack,
            int amount,
            @NotNull String requesterName,
            long currentTick,
            @NotNull List<ItemStack> missing,
            boolean directIngredient
    ) {
        UUID jobId = UUID.randomUUID();
        DelegatedJob job = new DelegatedJob(jobId, targetStack, amount, requesterName, currentTick, missing);
        job.setDirectIngredient(directIngredient);

        // Submit sub-requests to MineColonies via the Warehouse
        boolean allCreatedAndAssigned = true;
        for (ItemStack ingredient : missing) {
            try {
                com.minecolonies.api.colony.requestsystem.requestable.Stack stackRequestable =
                        new com.minecolonies.api.colony.requestsystem.requestable.Stack(ingredient);
                IToken<?> token = warehouse.createRequest(stackRequestable, false);
                if (token != null) {
                    job.trackIngredientToken(ingredient, token);
                    if (isSubRequestUnresolvableByColony(colony, token)) {
                        AE2Colonies.LOGGER.warn("Delegated sub-request for {} fell back to player/retrying resolver — aborting delegation for {}",
                                ingredient, targetStack);
                        allCreatedAndAssigned = false;
                        break;
                    }
                    AE2Colonies.LOGGER.info("Delegated sub-request created for {} x{} via Warehouse at {} (Job: {})",
                            ingredient, ingredient.getCount(), warehouse.getPosition(), jobId);
                } else {
                    AE2Colonies.LOGGER.warn("Failed to create sub-request token for {} (Warehouse returned null token)", ingredient);
                    allCreatedAndAssigned = false;
                    break;
                }
            } catch (Exception e) {
                AE2Colonies.LOGGER.error("Exception creating sub-request for {} in MineColonies: {}", ingredient, e.getMessage());
                allCreatedAndAssigned = false;
                break;
            }
        }

        if (!allCreatedAndAssigned) {
            cancelJobSubRequests(job);
            terminal.markCraftingFailed(targetStack);
            return null;
        }

        job.setState(DelegatedJobState.WAITING_FOR_COLONY, currentTick);
        activeJobs.put(jobId, job);
        terminal.setChanged();

        AE2Colonies.LOGGER.info("Started DelegatedCraftingJob {} for {} x{} (waiting on {} missing ingredients, direct={})",
                jobId, targetStack, amount, missing.size(), directIngredient);
        return job;
    }

    /**
     * Ticks the coordinator to check ingredient arrivals, trigger AE2 jobs,
     * and handle timeouts.
     */
    public void tick(long currentTick) {
        if (activeJobs.isEmpty() || !terminal.isTerminalOnline()) {
            return;
        }

        long timeoutTicks = AE2ColoniesConfig.SUB_REQUEST_TIMEOUT_TICKS.get();
        List<UUID> toRemove = new ArrayList<>();
        IWareHouse warehouse = WarehouseMEBridge.getWarehouseForTerminal(terminal);
        IColony colony = warehouse != null ? warehouse.getColony() : null;

        for (DelegatedJob job : activeJobs.values()) {
            // Check timeout
            if (!job.getState().isTerminal() && job.isTimedOut(currentTick, timeoutTicks)) {
                AE2Colonies.LOGGER.warn("DelegatedCraftingJob {} timed out after {} ticks waiting for ingredients for {}",
                        job.getJobId(), timeoutTicks, job.getTargetStack());
                cancelJobSubRequests(job);
                job.setState(DelegatedJobState.CANCELLED, currentTick);
                terminal.markCraftingFailed(job.getTargetStack());
                terminal.setChanged();

                com.ae2colonies.colony.ColonyNotificationHelper.sendColonyNotification(
                        terminal,
                        job.getTargetStack().getItem(),
                        net.minecraft.network.chat.Component.translatable(
                                "message.ae2colonies.delegation_timeout",
                                job.getTargetStack().getHoverName()
                        )
                );
                continue;
            }

            switch (job.getState()) {
                case WAITING_FOR_COLONY -> {
                    // Check if any sub-request failed or fell back to player resolver
                    if (colony != null) {
                        boolean anySubFailed = false;
                        for (IToken<?> token : job.getPendingIngredients().values()) {
                            if (isSubRequestUnresolvableByColony(colony, token)) {
                                anySubFailed = true;
                                break;
                            }
                        }
                        if (anySubFailed) {
                            AE2Colonies.LOGGER.warn("Sub-request for DelegatedCraftingJob {} failed or became unresolvable by colony — falling back for {}",
                                     job.getJobId(), job.getTargetStack());
                            cancelJobSubRequests(job);
                            job.setState(DelegatedJobState.FAILED, currentTick);
                            terminal.markCraftingFailed(job.getTargetStack());
                            terminal.setChanged();
                            continue;
                        }
                    }

                    // Check if all required ingredients have arrived in ME storage
                    if (terminal.getGrid() != null) {
                        if (job.getRequiredIngredients().isEmpty()) {
                            job.setState(DelegatedJobState.CANCELLED, currentTick);
                            terminal.setChanged();
                            continue;
                        }

                        // Aggregate required totals per item to handle multiple split stacks correctly
                        Map<AEItemKey, Long> requiredTotals = new HashMap<>();
                        for (ItemStack ingredient : job.getRequiredIngredients()) {
                            AEItemKey key = AEItemKey.of(ingredient);
                            if (key != null) {
                                requiredTotals.merge(key, (long) ingredient.getCount(), Long::sum);
                            }
                        }

                        boolean allPresent = !requiredTotals.isEmpty();
                        for (Map.Entry<AEItemKey, Long> entry : requiredTotals.entrySet()) {
                            ItemStack reqKeyStack = entry.getKey().toStack();
                            long inStorage = AE2IntegrationHelper.getAvailableCount(terminal.getGrid(), reqKeyStack, false);
                            if (inStorage < entry.getValue() && warehouse != null && terminal.isAllowDeposit()) {
                                // Also sweep any matching items that a courier placed into physical Warehouse racks
                                net.neoforged.neoforge.items.IItemHandler whHandler = warehouse.getItemHandlerCap();
                                if (whHandler != null) {
                                    for (int slot = 0; slot < whHandler.getSlots(); slot++) {
                                        ItemStack slotStack = whHandler.getStackInSlot(slot);
                                        if (!slotStack.isEmpty() && slotStack.getItem() == reqKeyStack.getItem()) {
                                            ItemStack extracted = whHandler.extractItem(slot, slotStack.getCount(), false);
                                            if (!extracted.isEmpty()) {
                                                ItemStack remainder = AE2IntegrationHelper.insertItem(
                                                        terminal.getGrid(), extracted, terminal.getActionSource());
                                                if (!remainder.isEmpty()) {
                                                    whHandler.insertItem(slot, remainder, false);
                                                }
                                            }
                                        }
                                    }
                                    inStorage = AE2IntegrationHelper.getAvailableCount(terminal.getGrid(), reqKeyStack, false);
                                }
                            }
                            if (inStorage < entry.getValue()) {
                                allPresent = false;
                                break;
                            }
                        }

                        if (allPresent) {
                            cancelJobSubRequests(job);
                            if (job.isDirectIngredient()) {
                                AE2Colonies.LOGGER.info("Direct ingredient arrived in ME storage for DelegatedCraftingJob {} ({} x{})!",
                                        job.getJobId(), job.getTargetStack(), job.getTargetAmount());
                                job.setState(DelegatedJobState.COMPLETED, currentTick);
                                terminal.setChanged();
                            } else {
                                AE2Colonies.LOGGER.info("All ingredients arrived in ME storage for DelegatedCraftingJob {}! Triggering AE2 craft for {} x{}",
                                        job.getJobId(), job.getTargetStack(), job.getTargetAmount());
                                // Set to AE2_CRAFTING before queuing request so isDelegating() returns false
                                // and does not block requestCrafting()!
                                job.setState(DelegatedJobState.AE2_CRAFTING, currentTick);

                                // Trigger the actual AE2 autocrafting job now that all ingredients are present
                                terminal.queueCraftingRequest(
                                        job.getTargetStack(),
                                        job.getTargetAmount(),
                                        "Delegated: " + job.getRequesterName()
                                );
                                terminal.setChanged();
                            }
                        }
                    }
                }
                case AE2_CRAFTING -> {
                    // Grace period of at least 40 ticks (2 seconds) after submitting before checking completion
                    // to give the async calculation queue time to start tracking
                    if (currentTick - job.getLastStateChangeTick() > 40) {
                        if (!terminal.isCrafting(job.getTargetStack())) {
                            long available = AE2IntegrationHelper.getAvailableCount(terminal.getGrid(), job.getTargetStack(), false);
                            if (available >= job.getTargetAmount()) {
                                AE2Colonies.LOGGER.info("DelegatedCraftingJob {} completed successfully! Target item {} is ready in ME storage.",
                                        job.getJobId(), job.getTargetStack());
                                job.setState(DelegatedJobState.COMPLETED, currentTick);
                                terminal.setChanged();
                            } else if (terminal.isCraftingFailedRecently(job.getTargetStack())) {
                                job.setState(DelegatedJobState.FAILED, currentTick);
                                terminal.setChanged();
                            }
                        }
                    }
                }
                case COMPLETED, CANCELLED, FAILED -> {
                    // Clean up terminal jobs after 200 ticks (10 seconds)
                    if (currentTick - job.getLastStateChangeTick() > 200) {
                        toRemove.add(job.getJobId());
                    }
                }
                default -> {}
            }
        }

        for (UUID id : toRemove) {
            activeJobs.remove(id);
        }
    }

    private void cancelJobSubRequests(DelegatedJob job) {
        IWareHouse warehouse = WarehouseMEBridge.getWarehouseForTerminal(terminal);
        IColony colony = warehouse != null ? warehouse.getColony() : null;
        if (colony != null) {
            for (IToken<?> token : job.getPendingIngredients().values()) {
                try {
                    colony.getRequestManager().updateRequestState(token, RequestState.CANCELLED);
                } catch (Exception e) {
                    AE2Colonies.LOGGER.debug("Could not cancel token {}: {}", token, e.getMessage());
                }
            }
        }
    }

    /**
     * Cancels a specific delegated job and all its active MineColonies requests.
     */
    public void cancelJob(UUID jobId, long currentTick) {
        DelegatedJob job = activeJobs.get(jobId);
        if (job != null && !job.getState().isTerminal()) {
            cancelJobSubRequests(job);
            job.setState(DelegatedJobState.CANCELLED, currentTick);
            terminal.setChanged();
        }
    }

    /**
     * Cancels all delegated jobs when the terminal is broken or unloaded.
     */
    public void cancelAll() {
        for (DelegatedJob job : activeJobs.values()) {
            if (!job.getState().isTerminal()) {
                cancelJobSubRequests(job);
                job.setState(DelegatedJobState.CANCELLED, 0);
            }
        }
        activeJobs.clear();
    }

    public Collection<DelegatedJob> getActiveJobs() {
        return Collections.unmodifiableCollection(activeJobs.values());
    }

    public void save(@NotNull CompoundTag tag, @NotNull HolderLookup.Provider provider) {
        ListTag list = new ListTag();
        for (DelegatedJob job : activeJobs.values()) {
            if (job.getState().isTerminal()) {
                continue;
            }
            CompoundTag jobTag = new CompoundTag();
            jobTag.store("JobId", UUIDUtil.CODEC, job.getJobId());
            jobTag.putString("Requester", job.getRequesterName());
            jobTag.putInt("TargetAmount", job.getTargetAmount());
            jobTag.putString("State", job.getState().name());
            jobTag.putLong("CreatedTick", job.getCreatedTick());
            jobTag.putBoolean("DirectIngredient", job.isDirectIngredient());

            Tag stackTag = ItemStack.OPTIONAL_CODEC.encodeStart(
                    provider.createSerializationContext(NbtOps.INSTANCE), job.getTargetStack()
            ).result().orElse(new CompoundTag());
            jobTag.put("TargetStack", stackTag);

            ListTag ingredientsTag = new ListTag();
            for (ItemStack reqIng : job.getRequiredIngredients()) {
                Tag ingTag = ItemStack.OPTIONAL_CODEC.encodeStart(
                        provider.createSerializationContext(NbtOps.INSTANCE), reqIng
                ).result().orElse(new CompoundTag());
                ingredientsTag.add(ingTag);
            }
            jobTag.put("RequiredIngredients", ingredientsTag);

            list.add(jobTag);
        }
        tag.put("DelegatedJobs", list);
    }

    public void load(@NotNull CompoundTag tag, @NotNull HolderLookup.Provider provider) {
        if (!tag.contains("DelegatedJobs")) {
            return;
        }
        activeJobs.clear();
        ListTag list = tag.getListOrEmpty("DelegatedJobs");
        for (int i = 0; i < list.size(); i++) {
            CompoundTag jobTag = list.getCompoundOrEmpty(i);
            try {
                UUID jobId = jobTag.read("JobId", UUIDUtil.CODEC).orElseThrow();
                String requester = jobTag.getStringOr("Requester", "");
                int amount = jobTag.getIntOr("TargetAmount", 0);
                String stateName = jobTag.getStringOr("State", "");
                boolean directIngredient = jobTag.getBooleanOr("DirectIngredient", false);

                ItemStack targetStack = ItemStack.OPTIONAL_CODEC.parse(
                        provider.createSerializationContext(NbtOps.INSTANCE), jobTag.get("TargetStack")
                ).result().orElse(ItemStack.EMPTY);

                List<ItemStack> requiredIngredients = new ArrayList<>();
                if (jobTag.contains("RequiredIngredients")) {
                    ListTag ingredientsTag = jobTag.getListOrEmpty("RequiredIngredients");
                    for (int j = 0; j < ingredientsTag.size(); j++) {
                        ItemStack ing = ItemStack.OPTIONAL_CODEC.parse(
                                provider.createSerializationContext(NbtOps.INSTANCE), ingredientsTag.getCompoundOrEmpty(j)
                        ).result().orElse(ItemStack.EMPTY);
                        if (!ing.isEmpty()) {
                            requiredIngredients.add(ing);
                        }
                    }
                }

                if (!targetStack.isEmpty()) {
                    DelegatedJobState state;
                    try {
                        state = DelegatedJobState.valueOf(stateName);
                    } catch (Exception e) {
                        state = DelegatedJobState.WAITING_FOR_COLONY;
                    }
                    if (state.isTerminal() || (state == DelegatedJobState.WAITING_FOR_COLONY && requiredIngredients.isEmpty())) {
                        continue;
                    }
                    // Rebase createdTick to 0 on load since terminal.tickCounter starts at 0
                    DelegatedJob job = new DelegatedJob(jobId, targetStack, amount, requester, 0L, requiredIngredients);
                    job.setDirectIngredient(directIngredient);
                    job.setState(state, 0L);
                    activeJobs.put(jobId, job);
                }
            } catch (Exception e) {
                AE2Colonies.LOGGER.debug("Failed to deserialize delegated job: {}", e.getMessage());
            }
        }
    }
}
