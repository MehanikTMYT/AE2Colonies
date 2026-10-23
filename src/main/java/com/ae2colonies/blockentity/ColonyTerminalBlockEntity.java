package com.ae2colonies.blockentity;

import appeng.api.config.Actionable;
import appeng.api.networking.GridFlags;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.IGridNodeListener;
import appeng.api.networking.IManagedGridNode;
import appeng.api.networking.crafting.ICraftingLink;
import appeng.api.networking.crafting.ICraftingRequester;
import appeng.api.networking.security.IActionHost;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEKey;
import appeng.blockentity.grid.AENetworkedBlockEntity;
import appeng.api.config.PowerMultiplier;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingSubmitResult;
import appeng.api.stacks.AEItemKey;
import com.ae2colonies.AE2Colonies;
import com.ae2colonies.ae2.AE2IntegrationHelper;
import com.ae2colonies.ae2.ColonyCraftingTracker;
import com.ae2colonies.block.ColonyTerminalBlock;
import com.ae2colonies.colony.WarehouseMEBridge;
import com.ae2colonies.domum.DomumOrnamentumHelper;
import com.ae2colonies.init.ModBlockEntities;
import com.ae2colonies.init.ModItems;
import com.ae2colonies.menu.ColonyTerminalMenu;
import com.google.common.collect.ImmutableSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.neoforged.neoforge.items.IItemHandler;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import com.minecolonies.api.util.ValueIOUtils;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;

public class ColonyTerminalBlockEntity extends AENetworkedBlockEntity
        implements ICraftingRequester, IActionHost, MenuProvider {

    public static class PendingCalculation {
        private final Future<ICraftingPlan> future;
        private final ItemStack stack;
        private final long amount;
        private final String requesterName;
        private final long createdTick;

        public PendingCalculation(Future<ICraftingPlan> future, ItemStack stack, long amount, String requesterName, long createdTick) {
            this.future = future;
            this.stack = stack;
            this.amount = amount;
            this.requesterName = requesterName;
            this.createdTick = createdTick;
        }

        public Future<ICraftingPlan> getFuture() { return future; }
        public ItemStack getStack() { return stack; }
        public long getAmount() { return amount; }
        public String getRequesterName() { return requesterName; }
        public long getCreatedTick() { return createdTick; }
    }

    private boolean allowDeposit = true;
    private boolean allowWithdraw = true;
    private boolean allowAutocraft = true;
    private int priority = 0;
    private boolean redstoneDisabled = false;

    private int linkedColonyId = -1;
    @Nullable
    private BlockPos linkedWarehousePos = null;

    private final ColonyCraftingTracker craftingTracker = new ColonyCraftingTracker();
    private final List<PendingCalculation> pendingCalculations = new CopyOnWriteArrayList<>();
    private final IActionSource actionSource = IActionSource.ofMachine(this);
    private final com.ae2colonies.subrequest.DelegatedCraftingCoordinator delegationCoordinator =
            new com.ae2colonies.subrequest.DelegatedCraftingCoordinator(this);

    public com.ae2colonies.subrequest.DelegatedCraftingCoordinator getDelegationCoordinator() {
        return delegationCoordinator;
    }
    
    private final java.util.Map<appeng.api.stacks.AEItemKey, Long> failedCrafts = new java.util.concurrent.ConcurrentHashMap<>();

    public void markCraftingFailed(ItemStack stack) {
        appeng.api.stacks.AEItemKey key = appeng.api.stacks.AEItemKey.of(stack);
        if (key != null) {
            failedCrafts.put(key, System.currentTimeMillis());
        }
    }

    public boolean isCraftingFailedRecently(ItemStack stack) {
        appeng.api.stacks.AEItemKey key = appeng.api.stacks.AEItemKey.of(stack);
        if (key == null) return false;
        long now = System.currentTimeMillis();
        failedCrafts.entrySet().removeIf(e -> now - e.getValue() > com.ae2colonies.config.AE2ColoniesConfig.CRAFTING_FAILURE_COOLDOWN_MS.get());
        return failedCrafts.containsKey(key);
    }

    public ColonyTerminalBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlockEntities.COLONY_TERMINAL.get(), pos, state);
    }

    @Override
    protected IManagedGridNode createMainNode() {
        return super.createMainNode()
                .setVisualRepresentation(ModItems.COLONY_TERMINAL.get())
                .setIdlePowerUsage(1.5)
                .setFlags(GridFlags.REQUIRE_CHANNEL)
                .addService(ICraftingRequester.class, this);
    }

    @Override
    protected Item getItemFromBlockEntity() {
        return ModItems.COLONY_TERMINAL.get();
    }

    private int tickCounter = 0;

    @Override
    public void onReady() {
        super.onReady();
        if (level != null && !level.isClientSide()) {
            this.redstoneDisabled = level.hasNeighborSignal(worldPosition);
            updateOnlineBlockState();
        }
        WarehouseMEBridge.registerTerminal(this);
    }

    public void serverTick() {
        if (level == null || level.isClientSide()) {
            return;
        }

        // Don't do any work during server shutdown
        if (WarehouseMEBridge.isShuttingDown()) {
            return;
        }

        Runnable task;
        while ((task = mainThreadTasks.poll()) != null) {
            task.run();
        }

        tickCounter++;
        delegationCoordinator.tick(tickCounter);
        // If not yet linked, retry every 40 ticks (2 seconds)
        // If linked, periodically re-verify every 200 ticks (10 seconds)
        if (linkedWarehousePos == null) {
            if (tickCounter % 40 == 0) {
                WarehouseMEBridge.registerTerminal(this);
            }
        } else {
            if (tickCounter % com.ae2colonies.config.AE2ColoniesConfig.TERMINAL_RECHECK_INTERVAL_TICKS.get() == 0) {
                WarehouseMEBridge.registerTerminal(this);
            }
        }

        // Process pending crafting calculations asynchronously
        if (!pendingCalculations.isEmpty()) {
            IGrid grid = getGrid();
            List<PendingCalculation> toRemove = new ArrayList<>();
            for (PendingCalculation pending : pendingCalculations) {
                if (pending.getFuture().isDone()) {
                    toRemove.add(pending);
                    if (grid != null) {
                        try {
                            ICraftingPlan plan = pending.getFuture().get();
                            if (plan != null) {
                                long missingCount = plan.missingItems() != null ? plan.missingItems().size() : 0;
                                AE2Colonies.LOGGER.info("Crafting plan completed for {}. Simulation: {}, Missing: {}", pending.getStack(), plan.simulation(), missingCount);
                                
                                if (missingCount > 0) {
                                    // Check if we can delegate missing ingredients to the colony instead of failing!
                                    if (delegationCoordinator.canDelegate(pending.getStack(), (int) pending.getAmount())) {
                                        delegationCoordinator.startDelegation(
                                                pending.getStack(),
                                                (int) pending.getAmount(),
                                                pending.getRequesterName(),
                                                tickCounter
                                        );
                                        continue;
                                    }

                                    // Otherwise mark as failed so MineColonies can fall back to its own workers
                                    markCraftingFailed(pending.getStack());
                                    AE2Colonies.LOGGER.warn("Crafting plan for {} has {} missing items — not submitting. " +
                                            "MineColonies workers should handle this recipe instead.", 
                                            pending.getStack(), missingCount);

                                    // Notify players in the colony
                                    List<String> missingDescriptions = new ArrayList<>();
                                    if (plan.missingItems() != null) {
                                        for (var entry : plan.missingItems()) {
                                            missingDescriptions.add(entry.getLongValue() + "x " + entry.getKey().getDisplayName().getString());
                                        }
                                    }
                                    String missingStr = missingDescriptions.isEmpty() ? "?" : String.join(", ", missingDescriptions);
                                    com.ae2colonies.colony.ColonyNotificationHelper.sendColonyNotification(
                                            this,
                                            pending.getStack().getItem(),
                                            Component.translatable("message.ae2colonies.missing_ingredients",
                                                    pending.getStack().getHoverName(),
                                                    missingStr)
                                    );
                                    continue;
                                }

                                int cpuCount = grid.getCraftingService().getCpus().size();
                                ICraftingSubmitResult result = AE2IntegrationHelper.submitCraftingJob(
                                        grid,
                                        plan,
                                        this,
                                        getActionSource()
                                    );

                                if (result != null && result.successful() && result.link() != null) {
                                    AE2Colonies.LOGGER.info("submitJob successful for {}. Tracking job...", pending.getStack());
                                    craftingTracker.trackJob(
                                            result.link(),
                                            java.util.UUID.randomUUID().toString(),
                                            pending.getStack(),
                                            pending.getAmount(),
                                            pending.getRequesterName()
                                    );
                                    setChanged();
                                } else {
                                    // Only mark as permanently failed for actual recipe issues,
                                    // NOT for temporary CPU unavailability
                                    boolean isCpuIssue = result != null && (
                                            result.errorCode() == appeng.api.networking.crafting.CraftingSubmitErrorCode.NO_CPU_FOUND
                                            || result.errorCode() == appeng.api.networking.crafting.CraftingSubmitErrorCode.NO_SUITABLE_CPU_FOUND
                                    );
                                    if (!isCpuIssue) {
                                        markCraftingFailed(pending.getStack());
                                    }
                                    AE2Colonies.LOGGER.warn("submitJob failed for {} (errorCode: {}, active CPUs on grid: {}{})",
                                            pending.getStack(), result != null ? result.errorCode() : "null", cpuCount,
                                            isCpuIssue ? " — will retry next cycle" : " — marked as failed");
                                    if (result != null && result.errorCode() == appeng.api.networking.crafting.CraftingSubmitErrorCode.NO_CPU_FOUND) {
                                        AE2Colonies.LOGGER.warn(">>> WARNING: No Crafting CPU found on ME network! Autocrafting requires at least one Crafting CPU (Crafting Storage multiblock) connected to the ME network. <<<");
                                        com.ae2colonies.colony.ColonyNotificationHelper.sendColonyNotification(
                                                this,
                                                pending.getStack().getItem(),
                                                Component.translatable("message.ae2colonies.no_cpu", pending.getStack().getHoverName())
                                        );
                                    } else if (result != null && result.errorCode() == appeng.api.networking.crafting.CraftingSubmitErrorCode.NO_SUITABLE_CPU_FOUND) {
                                        com.ae2colonies.colony.ColonyNotificationHelper.sendColonyNotification(
                                                this,
                                                pending.getStack().getItem(),
                                                Component.translatable("message.ae2colonies.cpu_busy", pending.getStack().getHoverName())
                                        );
                                    }
                                }
                            } else {
                                AE2Colonies.LOGGER.info("Crafting plan was null for {}", pending.getStack());
                            }
                        } catch (Exception e) {
                            AE2Colonies.LOGGER.error("Failed to complete crafting calculation for {}", pending.getStack(), e);
                        }
                    }
                } else if (tickCounter - pending.getCreatedTick() > com.ae2colonies.config.AE2ColoniesConfig.CRAFTING_TIMEOUT_TICKS.get()) {
                    AE2Colonies.LOGGER.info("Canceling pending calculation for {} after timeout", pending.getStack());
                    toRemove.add(pending);
                    pending.getFuture().cancel(true);
                }
            }
            pendingCalculations.removeAll(toRemove);
        }
    }

    @Override
    public void setRemoved() {
        // Cancel all pending crafting calculations
        for (PendingCalculation pending : pendingCalculations) {
            pending.getFuture().cancel(true);
        }
        pendingCalculations.clear();
        delegationCoordinator.cancelAll();
        WarehouseMEBridge.unregisterTerminal(this);
        super.setRemoved();
    }

    private void updateOnlineBlockState() {
        if (level != null && !level.isClientSide()) {
            boolean online = isTerminalOnline();
            BlockState currentState = getBlockState();
            if (currentState.hasProperty(ColonyTerminalBlock.ONLINE)
                    && currentState.getValue(ColonyTerminalBlock.ONLINE) != online) {
                level.setBlock(worldPosition, currentState.setValue(ColonyTerminalBlock.ONLINE, online), 3);
            }
        }
    }

    @Override
    public void onMainNodeStateChanged(IGridNodeListener.State state) {
        super.onMainNodeStateChanged(state);
        updateOnlineBlockState();
    }

    // --- ICraftingRequester Implementation ---

    @Override
    public ImmutableSet<ICraftingLink> getRequestedJobs() {
        return craftingTracker.getRequestedJobs();
    }

    @Override
    public long insertCraftedItems(ICraftingLink link, AEKey what, long amount, Actionable mode) {
        IGrid grid = getMainNode().getGrid();
        if (grid == null) {
            return 0;
        }
        
        long inserted = grid.getStorageService().getInventory().insert(what, amount, mode, getActionSource());
        
        if (mode == Actionable.MODULATE && inserted > 0) {
            craftingTracker.onCrafted(link, inserted);
        }
        
        return inserted;
    }

    @Override
    public void jobStateChange(ICraftingLink link) {
        AE2Colonies.LOGGER.info("jobStateChange called for link: {} (isDone: {}, isCanceled: {})", link.getCraftingID(), link.isDone(), link.isCanceled());
        if (link.isDone()) {
            craftingTracker.onJobComplete(link);
        } else if (link.isCanceled()) {
            craftingTracker.onJobCanceled(link);
        }
    }

    @Override
    public IGridNode getActionableNode() {
        return getMainNode().getNode();
    }

    public IActionSource getActionSource() {
        if (level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            IGridNode node = getMainNode().getNode();
            if (node != null) {
                java.util.UUID ownerId = node.getOwningPlayerProfileId();
                if (ownerId != null) {
                    Player player = serverLevel.getPlayerByUUID(ownerId);
                    if (player != null) {
                        return IActionSource.ofPlayer(player, this);
                    }
                }
            }
            if (!serverLevel.players().isEmpty()) {
                return IActionSource.ofPlayer(serverLevel.players().get(0), this);
            }
        }
        return actionSource;
    }

    public ColonyCraftingTracker getCraftingTracker() {
        return craftingTracker;
    }

    // --- Configuration & Colony Association ---

    public boolean isAllowDeposit() {
        return allowDeposit;
    }

    public void setAllowDeposit(boolean allowDeposit) {
        this.allowDeposit = allowDeposit;
        setChanged();
    }

    public boolean isAllowWithdraw() {
        return allowWithdraw;
    }

    public void setAllowWithdraw(boolean allowWithdraw) {
        this.allowWithdraw = allowWithdraw;
        setChanged();
    }

    public boolean isAllowAutocraft() {
        return allowAutocraft;
    }

    public void setAllowAutocraft(boolean allowAutocraft) {
        this.allowAutocraft = allowAutocraft;
        setChanged();
    }

    public int getPriority() {
        return priority;
    }

    public void setPriority(int priority) {
        this.priority = Math.max(-10, Math.min(10, priority));
        setChanged();
    }

    public boolean isRedstoneDisabled() {
        return redstoneDisabled;
    }

    public void setRedstoneDisabled(boolean disabled) {
        if (this.redstoneDisabled != disabled) {
            this.redstoneDisabled = disabled;
            setChanged();
            updateOnlineBlockState();
        }
    }

    public void cancelCraftingJob(int index) {
        craftingTracker.cancelJob(index);
        setChanged();
    }

    public int getLinkedColonyId() {
        return linkedColonyId;
    }

    @Nullable
    public BlockPos getLinkedWarehousePos() {
        return linkedWarehousePos;
    }

    public void setLinkedWarehouse(int colonyId, @Nullable BlockPos warehousePos) {
        this.linkedColonyId = colonyId;
        this.linkedWarehousePos = warehousePos;
        setChanged();
        markForUpdate();
    }

    @Override
    protected void writeToStream(RegistryFriendlyByteBuf data) {
        super.writeToStream(data);
        data.writeInt(linkedColonyId);
        data.writeBoolean(linkedWarehousePos != null);
        if (linkedWarehousePos != null) {
            data.writeBlockPos(linkedWarehousePos);
        }
    }

    @Override
    protected boolean readFromStream(RegistryFriendlyByteBuf data) {
        boolean changed = super.readFromStream(data);
        int oldColony = this.linkedColonyId;
        BlockPos oldWh = this.linkedWarehousePos;
        this.linkedColonyId = data.readInt();
        boolean hasWh = data.readBoolean();
        this.linkedWarehousePos = hasWh ? data.readBlockPos() : null;
        return changed || oldColony != this.linkedColonyId || (oldWh == null ? this.linkedWarehousePos != null : !oldWh.equals(this.linkedWarehousePos));
    }

    public boolean isTerminalOnline() {
        if (redstoneDisabled && com.ae2colonies.config.AE2ColoniesConfig.ENABLE_REDSTONE_CONTROL.get()) {
            return false;
        }
        return getMainNode().isOnline();
    }

    @Nullable
    public IGrid getGrid() {
        return getMainNode().getGrid();
    }

    private static boolean matchesCraftingStack(@NotNull ItemStack a, @NotNull ItemStack b) {
        if (ItemStack.isSameItemSameComponents(a, b)) {
            return true;
        }
        if (DomumOrnamentumHelper.isDOBlock(a) || DomumOrnamentumHelper.isDOBlock(b)) {
            return false;
        }
        return a.getItem() == b.getItem();
    }

    public boolean isDirectCrafting(@NotNull ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        for (ColonyCraftingTracker.CraftingJobInfo job : craftingTracker.getActiveJobs()) {
            if (matchesCraftingStack(job.getStack(), stack)) {
                return true;
            }
        }
        for (PendingCalculation pending : pendingCalculations) {
            if (matchesCraftingStack(pending.getStack(), stack)) {
                return true;
            }
        }
        AEItemKey key = AEItemKey.of(stack);
        if (key != null && queuedCraftingItems.contains(key)) {
            return true;
        }
        if (delegationCoordinator.isDelegating(stack)) {
            return true;
        }
        return false;
    }

    public boolean isCrafting(@NotNull ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        if (isDirectCrafting(stack)) {
            return true;
        }
        if (level != null && DomumOrnamentumHelper.isDOBlock(stack)) {
            DomumOrnamentumHelper.DOMaterialCost cost = DomumOrnamentumHelper.getMaterialCost(level, stack);
            if (cost != null) {
                for (ItemStack ingredient : cost.getIngredients()) {
                    if (isDirectCrafting(ingredient)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private long getDirectCraftedProgress(@NotNull ItemStack stack) {
        if (stack.isEmpty()) {
            return 0;
        }
        long total = 0;
        for (ColonyCraftingTracker.CraftingJobInfo job : craftingTracker.getActiveJobs()) {
            if (matchesCraftingStack(job.getStack(), stack)) {
                total += job.getAmountCrafted();
            }
        }
        return total;
    }

    public long getCraftedProgress(@NotNull ItemStack stack) {
        if (stack.isEmpty()) {
            return 0;
        }
        long total = getDirectCraftedProgress(stack);
        if (level != null && DomumOrnamentumHelper.isDOBlock(stack)) {
            DomumOrnamentumHelper.DOMaterialCost cost = DomumOrnamentumHelper.getMaterialCost(level, stack);
            if (cost != null) {
                for (ItemStack ingredient : cost.getIngredients()) {
                    total += getDirectCraftedProgress(ingredient);
                }
            }
        }
        return total;
    }

    private final java.util.Set<AEItemKey> queuedCraftingItems = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> mainThreadTasks = new java.util.concurrent.ConcurrentLinkedQueue<>();

    public void queueCraftingRequest(@NotNull ItemStack stack, long amount, @NotNull String requesterName) {
        AEItemKey key = AEItemKey.of(stack);
        if (key != null) {
            queuedCraftingItems.add(key);
        }
        mainThreadTasks.add(() -> {
            if (key != null) {
                queuedCraftingItems.remove(key);
            }
            requestCrafting(stack, amount, requesterName);
        });
    }

    public void requestCrafting(@NotNull ItemStack stack, long amount, @NotNull String requesterName) {
        AE2Colonies.LOGGER.info("Entering requestCrafting for {} x{} (requester: {})", stack, amount, requesterName);
        if (!isTerminalOnline() || !isAllowAutocraft() || stack.isEmpty()) {
            AE2Colonies.LOGGER.info("requestCrafting blocked: online={}, autocraft={}, isEmpty={}", isTerminalOnline(), isAllowAutocraft(), stack.isEmpty());
            return;
        }
        if (isDirectCrafting(stack)) {
            AE2Colonies.LOGGER.info("requestCrafting blocked: isDirectCrafting() returned true for {}", stack);
            return;
        }
        if (craftingTracker.getActiveJobs().size() + pendingCalculations.size() >= com.ae2colonies.config.AE2ColoniesConfig.MAX_CONCURRENT_CRAFTING_JOBS.get()) {
            AE2Colonies.LOGGER.info("requestCrafting blocked: max concurrent crafting jobs ({}) reached", com.ae2colonies.config.AE2ColoniesConfig.MAX_CONCURRENT_CRAFTING_JOBS.get());
            return;
        }
        IGrid grid = getGrid();
        if (grid == null || level == null) {
            AE2Colonies.LOGGER.info("requestCrafting blocked: grid or level is null");
            return;
        }

        Future<ICraftingPlan> future = AE2IntegrationHelper.requestCraftingCalculation(
                level,
                grid,
                this,
                stack,
                amount
        );
        if (future != null) {
            pendingCalculations.add(new PendingCalculation(
                    future,
                    stack.copyWithCount((int) Math.min(amount, stack.getMaxStackSize())),
                    amount,
                    requesterName,
                    tickCounter
            ));
            AE2Colonies.LOGGER.info("Queued crafting calculation for {} x{} (by {})", stack, amount, requesterName);
        } else {
            AE2Colonies.LOGGER.info("requestCrafting future was null for {}", stack);
        }
    }

    public boolean canSynthesizeDOBlock(@NotNull ItemStack stack, int count) {
        if (!isTerminalOnline() || !isAllowAutocraft() || stack.isEmpty() || !com.ae2colonies.config.AE2ColoniesConfig.ENABLE_DO_BLOCK_SYNTHESIS.get()) {
            AE2Colonies.LOGGER.info("canSynthesizeDOBlock: rejected (online={}, autocraft={}, empty={})", isTerminalOnline(), isAllowAutocraft(), stack.isEmpty());
            return false;
        }
        if (!DomumOrnamentumHelper.isDOBlock(stack)) {
            return false; // Not a DO block — no logging needed, this is expected for most items
        }
        if (isCraftingFailedRecently(stack)) {
            return false;
        }
        IGrid grid = getGrid();
        if (grid == null || level == null) {
            AE2Colonies.LOGGER.info("canSynthesizeDOBlock: rejected for {} (grid={}, level={})", stack, grid != null, level != null);
            return false;
        }
        if (grid.getActiveMachines(MEArchitectsCutterBlockEntity.class).isEmpty()) {
            AE2Colonies.LOGGER.info("canSynthesizeDOBlock: rejected for {} — no ME Architect's Cutter found in network", stack);
            return false;
        }

        DomumOrnamentumHelper.DOMaterialCost cost = DomumOrnamentumHelper.getMaterialCost(level, stack);
        if (cost == null) {
            AE2Colonies.LOGGER.info("canSynthesizeDOBlock: rejected for {} — getMaterialCost returned null", stack);
            return false;
        }

        int batches = (int) Math.ceil((double) count / cost.getYield());
        boolean hasCpus = !grid.getCraftingService().getCpus().isEmpty();
        for (ItemStack ingredient : cost.getIngredients()) {
            int needed = batches * ingredient.getCount();
            int available = AE2IntegrationHelper.getAvailableCount(grid, ingredient, false);
            if (available < needed) {
                if (isCraftingFailedRecently(ingredient)) {
                    AE2Colonies.LOGGER.info("canSynthesizeDOBlock: rejected for {} — ingredient {} failed crafting recently", stack, ingredient);
                    return false;
                }
                int shortfall = needed - available;
                boolean canObtain = isDirectCrafting(ingredient)
                        || (hasCpus && (AE2IntegrationHelper.canCraft(grid, ingredient, shortfall)
                                || delegationCoordinator.canDelegate(ingredient, shortfall)))
                        || delegationCoordinator.canDelegateDirectIngredient(ingredient, shortfall);
                if (!canObtain) {
                    AE2Colonies.LOGGER.info("canSynthesizeDOBlock: rejected for {} — missing ingredient {} (need {}, have {}, cannot craft/delegate)", stack, ingredient, needed, available);
                    return false;
                }
                AE2Colonies.LOGGER.debug("canSynthesizeDOBlock: ingredient {} can be crafted/delegated (need {}, have {}, will craft {})", ingredient, needed, available, shortfall);
            }
        }
        AE2Colonies.LOGGER.info("canSynthesizeDOBlock: APPROVED for {} x{}", stack, count);
        return true;
    }

    public boolean canSynthesizeDOBlockWithoutDelegation(@NotNull ItemStack stack, int count) {
        if (!canSynthesizeDOBlock(stack, count)) {
            return false;
        }
        IGrid grid = getGrid();
        if (grid == null || level == null) {
            return false;
        }
        DomumOrnamentumHelper.DOMaterialCost cost = DomumOrnamentumHelper.getMaterialCost(level, stack);
        if (cost == null) {
            return false;
        }
        int batches = (int) Math.ceil((double) count / cost.getYield());
        boolean hasCpus = !grid.getCraftingService().getCpus().isEmpty();
        for (ItemStack ingredient : cost.getIngredients()) {
            int needed = batches * ingredient.getCount();
            int available = AE2IntegrationHelper.getAvailableCount(grid, ingredient, false);
            if (available < needed) {
                int shortfall = needed - available;
                boolean canObtainDirectly = ( isDirectCrafting(ingredient) && !delegationCoordinator.isDelegating(ingredient) )
                        || (hasCpus && AE2IntegrationHelper.canCraft(grid, ingredient, shortfall));
                if (!canObtainDirectly) {
                    return false;
                }
            }
        }
        return true;
    }

    private void dropStackSafely(@NotNull ItemStack stack) {
        if (stack.isEmpty() || level == null) {
            return;
        }
        int maxSize = Math.min(stack.getMaxStackSize(), 64);
        int remaining = stack.getCount();
        while (remaining > 0) {
            int chunk = Math.min(remaining, maxSize);
            net.minecraft.world.entity.item.ItemEntity drop = new net.minecraft.world.entity.item.ItemEntity(
                    level, worldPosition.getX() + 0.5, worldPosition.getY() + 1, worldPosition.getZ() + 0.5, stack.copyWithCount(chunk));
            level.addFreshEntity(drop);
            remaining -= chunk;
        }
    }

    public boolean synthesizeDOBlock(@NotNull ItemStack stack, int count) {
        if (!canSynthesizeDOBlock(stack, count)) {
            return false;
        }
        IGrid grid = getGrid();
        if (grid == null || level == null) {
            return false;
        }

        DomumOrnamentumHelper.DOMaterialCost cost = DomumOrnamentumHelper.getMaterialCost(level, stack);
        if (cost == null) {
            return false;
        }

        int batches = (int) Math.ceil((double) count / cost.getYield());
        int producedCount = batches * cost.getYield();
        boolean hasCpus = !grid.getCraftingService().getCpus().isEmpty();
        
        // First pass: check if we need to queue crafting or colony delegation for any missing ingredients
        boolean needsCrafting = false;
        for (ItemStack ingredient : cost.getIngredients()) {
            int needed = batches * ingredient.getCount();
            int available = AE2IntegrationHelper.getAvailableCount(grid, ingredient, false);
            if (available < needed) {
                int shortfall = needed - available;
                if (!isDirectCrafting(ingredient)) {
                    String reqName = "DO Synthesis: " + stack.getHoverName().getString();
                    if (hasCpus && (AE2IntegrationHelper.canCraft(grid, ingredient, shortfall)
                            || delegationCoordinator.canDelegate(ingredient, shortfall))) {
                        AE2Colonies.LOGGER.info("synthesizeDOBlock: queuing AE2 crafting for ingredient {} x{} (for {} x{})", 
                                ingredient, shortfall, stack, count);
                        queueCraftingRequest(ingredient.copyWithCount(1), shortfall, reqName);
                    } else if (delegationCoordinator.canDelegateDirectIngredient(ingredient, shortfall)) {
                        AE2Colonies.LOGGER.info("synthesizeDOBlock: delegating direct ingredient {} x{} to colony (for {} x{})", 
                                ingredient, shortfall, stack, count);
                        ItemStack ingCopy = ingredient.copyWithCount(1);
                        mainThreadTasks.add(() -> delegationCoordinator.startDirectIngredientDelegation(ingCopy, shortfall, reqName, tickCounter));
                    }
                }
                needsCrafting = true;
            }
        }
        
        if (needsCrafting) {
            // Ingredients are being crafted — synthesis will complete in a future cycle
            return true;
        }
        
        // Second pass: all ingredients available, extract and synthesize
        List<ItemStack> extractedIngredients = new ArrayList<>();
        boolean success = true;

        for (ItemStack ingredient : cost.getIngredients()) {
            int needed = batches * ingredient.getCount();
            ItemStack toExtract = ingredient.copyWithCount(needed);
            ItemStack extracted = AE2IntegrationHelper.extractItem(grid, toExtract, getActionSource(), false);
            if (extracted.getCount() < needed) {
                success = false;
                if (!extracted.isEmpty()) {
                    extractedIngredients.add(extracted);
                }
                break;
            }
            extractedIngredients.add(extracted);
        }

        if (!success) {
            for (ItemStack rollback : extractedIngredients) {
                ItemStack remainder = AE2IntegrationHelper.insertItem(grid, rollback, getActionSource());
                if (!remainder.isEmpty()) {
                    dropStackSafely(remainder);
                }
            }
            return false;
        }

        double powerNeeded = 20.0 * producedCount;
        double powerExtracted = grid.getEnergyService().extractAEPower(powerNeeded, Actionable.SIMULATE, PowerMultiplier.CONFIG);
        if (powerExtracted < powerNeeded) {
            // Not enough power — rollback ingredients
            for (ItemStack rollback : extractedIngredients) {
                ItemStack remainder = AE2IntegrationHelper.insertItem(grid, rollback, getActionSource());
                if (!remainder.isEmpty()) {
                    dropStackSafely(remainder);
                }
            }
            return false;
        }
        grid.getEnergyService().extractAEPower(powerNeeded, Actionable.MODULATE, PowerMultiplier.CONFIG);

        ItemStack synthesized = DomumOrnamentumHelper.synthesizeDOBlock(stack, producedCount);
        ItemStack remainder = AE2IntegrationHelper.insertItem(grid, synthesized, getActionSource());
        if (!remainder.isEmpty()) {
            dropStackSafely(remainder);
        }
        AE2Colonies.LOGGER.info("Synthesized DO Block {} x{} (requested {}) into AE2 storage", stack, producedCount, count);
        return true;
    }

    // --- NBT Serialization ---

    // PORT(26.1): ValueIO. The 1.21.1 CompoundTag layout is kept (same keys) and bridged with MineColonies' ValueIOUtils.
    @Override
    public void saveAdditional(@NotNull ValueOutput output) {
        super.saveAdditional(output);
        CompoundTag tag = new CompoundTag();
        saveLegacy(tag, ValueIOUtils.registries(level));
        ValueIOUtils.writeAsTag(output, tag);
    }

    private void saveLegacy(@NotNull CompoundTag tag, @NotNull HolderLookup.Provider provider) {
        tag.putBoolean("AllowDeposit", allowDeposit);
        tag.putBoolean("AllowWithdraw", allowWithdraw);
        tag.putBoolean("AllowAutocraft", allowAutocraft);
        tag.putInt("Priority", priority);
        tag.putBoolean("RedstoneDisabled", redstoneDisabled);
        tag.putInt("ColonyId", linkedColonyId);
        if (linkedWarehousePos != null) {
            tag.putInt("WhX", linkedWarehousePos.getX());
            tag.putInt("WhY", linkedWarehousePos.getY());
            tag.putInt("WhZ", linkedWarehousePos.getZ());
        }
        craftingTracker.writeToNBT(tag, provider);
        delegationCoordinator.save(tag, provider);
    }

    @Override
    public void loadTag(@NotNull ValueInput input) {
        super.loadTag(input);
        loadLegacy(ValueIOUtils.readAsTag(input), input.lookup());
    }

    private void loadLegacy(@NotNull CompoundTag tag, @NotNull HolderLookup.Provider provider) {
        if (tag.contains("AllowDeposit")) allowDeposit = tag.getBooleanOr("AllowDeposit", false);
        if (tag.contains("AllowWithdraw")) allowWithdraw = tag.getBooleanOr("AllowWithdraw", false);
        if (tag.contains("AllowAutocraft")) allowAutocraft = tag.getBooleanOr("AllowAutocraft", false);
        if (tag.contains("Priority")) priority = tag.getIntOr("Priority", 0);
        if (tag.contains("RedstoneDisabled")) redstoneDisabled = tag.getBooleanOr("RedstoneDisabled", false);
        if (tag.contains("ColonyId")) linkedColonyId = tag.getIntOr("ColonyId", 0);
        if (tag.contains("WhX")) {
            linkedWarehousePos = new BlockPos(tag.getIntOr("WhX", 0), tag.getIntOr("WhY", 0), tag.getIntOr("WhZ", 0));
        }
        try {
            craftingTracker.readFromNBT(tag, provider, this);
        } catch (Exception e) {
            AE2Colonies.LOGGER.warn("Failed to load crafting tracker data for Colony Terminal at {}", worldPosition, e);
        }
        try {
            delegationCoordinator.load(tag, provider);
        } catch (Exception e) {
            AE2Colonies.LOGGER.warn("Failed to load delegation coordinator data for Colony Terminal at {}", worldPosition, e);
        }
    }

    // --- MenuProvider ---

    @Override
    public Component getDisplayName() {
        return Component.translatable("block.ae2colonies.colony_terminal");
    }

    @Nullable
    @Override
    public AbstractContainerMenu createMenu(int containerId, Inventory playerInventory, Player player) {
        return new ColonyTerminalMenu(containerId, playerInventory, this);
    }

    // --- IItemHandler Capability ---

    private IItemHandler itemHandler;

    public IItemHandler getItemHandler(@Nullable Direction side) {
        if (itemHandler == null) {
            itemHandler = new ColonyTerminalItemHandler();
        }
        return itemHandler;
    }

    private class ColonyTerminalItemHandler implements IItemHandler {
        private List<ItemStack> cachedStacks = java.util.Collections.emptyList();
        private long lastCacheTick = -1;

        private void refreshCache() {
            if (level == null) return;
            long currentTick = level.getGameTime();
            int cacheDuration = com.ae2colonies.config.AE2ColoniesConfig.ITEM_CACHE_DURATION_TICKS.get();
            if (lastCacheTick >= 0 && currentTick - lastCacheTick < cacheDuration) {
                return;
            }
            lastCacheTick = currentTick;

            if (!isTerminalOnline() || getGrid() == null) {
                cachedStacks = java.util.Collections.emptyList();
                return;
            }

            appeng.api.storage.MEStorage storage = AE2IntegrationHelper.getStorage(getGrid());
            if (storage == null) {
                cachedStacks = java.util.Collections.emptyList();
                return;
            }

            appeng.api.stacks.KeyCounter counter = new appeng.api.stacks.KeyCounter();
            storage.getAvailableStacks(counter);

            List<ItemStack> list = new ArrayList<>();
            for (java.util.Map.Entry<AEKey, Long> entry : counter) {
                if (entry.getKey() instanceof AEItemKey itemKey && entry.getValue() > 0) {
                    int count = (int) Math.min(itemKey.getItem().getDefaultMaxStackSize(), entry.getValue());
                    list.add(itemKey.toStack(count));
                }
            }
            cachedStacks = list;
        }

        @Override
        public int getSlots() {
            refreshCache();
            return cachedStacks.size() + 1;
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            refreshCache();
            if (slot >= 0 && slot < cachedStacks.size()) {
                return cachedStacks.get(slot);
            }
            return ItemStack.EMPTY;
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (stack.isEmpty() || !isTerminalOnline() || !isAllowDeposit() || getGrid() == null) {
                return stack;
            }
            ItemStack rem = AE2IntegrationHelper.insertItem(
                    getGrid(),
                    stack,
                    getActionSource(),
                    simulate ? Actionable.SIMULATE : Actionable.MODULATE
            );
            if (!simulate && rem.getCount() < stack.getCount()) {
                lastCacheTick = -1;
            }
            return rem;
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            if (amount <= 0 || !isTerminalOnline() || !isAllowWithdraw() || getGrid() == null) {
                return ItemStack.EMPTY;
            }
            refreshCache();
            if (slot < 0 || slot >= cachedStacks.size()) {
                return ItemStack.EMPTY;
            }

            ItemStack target = cachedStacks.get(slot);
            if (target.isEmpty()) {
                return ItemStack.EMPTY;
            }

            int safeAmount = Math.min(amount, target.getMaxStackSize());
            ItemStack request = target.copyWithCount(safeAmount);

            // 1. Try extract from AE2 storage
            ItemStack extracted = AE2IntegrationHelper.extractItem(
                    getGrid(),
                    request,
                    getActionSource(),
                    simulate ? Actionable.SIMULATE : Actionable.MODULATE
            );

            if (!extracted.isEmpty()) {
                if (!simulate) {
                    lastCacheTick = -1;
                }
                return extracted;
            }

            // 2. Try DO Block synthesis on the fly if craftable
            if (isAllowAutocraft() && DomumOrnamentumHelper.isDOBlock(request)) {
                if (!simulate && canSynthesizeDOBlock(request, safeAmount)) {
                    if (synthesizeDOBlock(request, safeAmount)) {
                        ItemStack doExtracted = AE2IntegrationHelper.extractItem(
                                getGrid(),
                                request,
                                getActionSource(),
                                Actionable.MODULATE
                        );
                        if (!doExtracted.isEmpty()) {
                            lastCacheTick = -1;
                            return doExtracted;
                        }
                    }
                }
            }

            // 3. Autocrafting trigger
            if (isAllowAutocraft() && !isCraftingFailedRecently(request)) {
                if (AE2IntegrationHelper.isCraftable(getGrid(), request)) {
                    if (!simulate && !isCrafting(request)) {
                        queueCraftingRequest(request.copyWithCount(1), safeAmount, "ItemHandler Request");
                    }
                }
            }

            return ItemStack.EMPTY;
        }

        @Override
        public int getSlotLimit(int slot) {
            return 64;
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return isTerminalOnline() && isAllowDeposit();
        }
    }
}
