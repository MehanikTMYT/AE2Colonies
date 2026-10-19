package com.ae2colonies.ae2;

import com.ae2colonies.AE2Colonies;

import appeng.api.config.Actionable;
import appeng.api.networking.IGrid;
import appeng.api.networking.IGridNode;
import appeng.api.networking.crafting.CalculationStrategy;
import appeng.api.networking.crafting.ICraftingPlan;
import appeng.api.networking.crafting.ICraftingRequester;
import appeng.api.networking.crafting.ICraftingService;
import appeng.api.networking.crafting.ICraftingSubmitResult;
import appeng.api.networking.security.IActionSource;
import appeng.api.stacks.AEItemKey;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.MEStorage;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import appeng.api.crafting.IPatternDetails;
import appeng.api.stacks.GenericStack;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.function.Predicate;

public class AE2IntegrationHelper {

    @Nullable
    public static IGrid getGrid(@Nullable IGridNode node) {
        if (node == null) {
            return null;
        }
        return node.getGrid();
    }

    public static boolean isNodeOnline(@Nullable IGridNode node) {
        return node != null && node.isOnline();
    }

    @Nullable
    public static MEStorage getStorage(@Nullable IGrid grid) {
        if (grid == null) {
            return null;
        }
        return grid.getStorageService().getInventory();
    }

    @Nullable
    public static ICraftingService getCraftingService(@Nullable IGrid grid) {
        if (grid == null) {
            return null;
        }
        return grid.getCraftingService();
    }

    public static boolean isNetworkPowered(@Nullable IGrid grid) {
        if (grid == null) {
            return false;
        }
        return grid.getEnergyService().isNetworkPowered();
    }

    public static int getAvailableCount(@Nullable IGrid grid, @NotNull ItemStack stack, boolean matchNBT) {
        MEStorage storage = getStorage(grid);
        if (storage == null) {
            return 0;
        }

        AEItemKey targetKey = AEItemKey.of(stack);
        if (targetKey == null) {
            return 0;
        }

        KeyCounter counter = new KeyCounter();
        storage.getAvailableStacks(counter);

        if (matchNBT) {
            return (int) Math.min(Integer.MAX_VALUE, counter.get(targetKey));
        } else {
            long total = 0;
            for (Map.Entry<AEKey, Long> entry : counter) {
                if (entry.getKey() instanceof AEItemKey itemKey) {
                    if (itemKey.getItem() == stack.getItem()) {
                        total += entry.getValue();
                    }
                }
            }
            return (int) Math.min(Integer.MAX_VALUE, total);
        }
    }

    public static int getAvailableCount(@Nullable IGrid grid, @NotNull Predicate<ItemStack> predicate) {
        MEStorage storage = getStorage(grid);
        if (storage == null) {
            return 0;
        }

        KeyCounter counter = new KeyCounter();
        storage.getAvailableStacks(counter);

        long total = 0;
        for (Map.Entry<AEKey, Long> entry : counter) {
            if (entry.getKey() instanceof AEItemKey itemKey) {
                ItemStack is = itemKey.toStack((int) Math.min(Integer.MAX_VALUE, entry.getValue()));
                if (predicate.test(is)) {
                    total += entry.getValue();
                }
            }
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    @NotNull
    public static List<ItemStack> getMatchingItemStacks(@Nullable IGrid grid, @NotNull Predicate<ItemStack> predicate) {
        List<ItemStack> result = new ArrayList<>();
        MEStorage storage = getStorage(grid);
        if (storage == null) {
            return result;
        }

        KeyCounter counter = new KeyCounter();
        storage.getAvailableStacks(counter);

        for (Map.Entry<AEKey, Long> entry : counter) {
            if (entry.getKey() instanceof AEItemKey itemKey) {
                int maxStack = Math.min(itemKey.getItem().getDefaultMaxStackSize(), 64);
                // Test with a single stack to check predicate
                ItemStack testStack = itemKey.toStack(1);
                if (predicate.test(testStack)) {
                    // Split full available count into safe-sized stacks
                    long remaining = entry.getValue();
                    while (remaining > 0) {
                        int chunk = (int) Math.min(maxStack, remaining);
                        result.add(itemKey.toStack(chunk));
                        remaining -= chunk;
                    }
                }
            }
        }
        return result;
    }

    @NotNull
    public static ItemStack extractItem(@Nullable IGrid grid, @NotNull ItemStack request, @NotNull IActionSource source) {
        return extractItem(grid, request, source, Actionable.MODULATE, true);
    }

    @NotNull
    public static ItemStack extractItem(@Nullable IGrid grid, @NotNull ItemStack request, @NotNull IActionSource source, boolean matchNBT) {
        return extractItem(grid, request, source, Actionable.MODULATE, matchNBT);
    }

    @NotNull
    public static ItemStack extractItem(@Nullable IGrid grid, @NotNull ItemStack request, @NotNull IActionSource source, Actionable mode) {
        return extractItem(grid, request, source, mode, true);
    }

    @NotNull
    public static ItemStack extractItem(@Nullable IGrid grid, @NotNull ItemStack request, @NotNull IActionSource source, Actionable mode, boolean matchNBT) {
        if (request.isEmpty()) {
            return ItemStack.EMPTY;
        }

        MEStorage storage = getStorage(grid);
        if (storage == null) {
            return ItemStack.EMPTY;
        }

        AEItemKey key = AEItemKey.of(request);
        if (key == null) {
            return ItemStack.EMPTY;
        }

        long extracted = storage.extract(key, request.getCount(), mode, source);
        if (extracted > 0) {
            ItemStack result = request.copy();
            result.setCount((int) extracted);
            return result;
        }

        if (!matchNBT) {
            KeyCounter counter = new KeyCounter();
            storage.getAvailableStacks(counter);
            for (Map.Entry<AEKey, Long> entry : counter) {
                if (entry.getKey() instanceof AEItemKey itemKey && entry.getValue() > 0 && itemKey.getItem() == request.getItem()) {
                    long altExtracted = storage.extract(itemKey, request.getCount(), mode, source);
                    if (altExtracted > 0) {
                        return itemKey.toStack((int) altExtracted);
                    }
                }
            }
        }

        return ItemStack.EMPTY;
    }

    @NotNull
    public static ItemStack insertItem(@Nullable IGrid grid, @NotNull ItemStack stack, @NotNull IActionSource source) {
        return insertItem(grid, stack, source, Actionable.MODULATE);
    }

    @NotNull
    public static ItemStack insertItem(@Nullable IGrid grid, @NotNull ItemStack stack, @NotNull IActionSource source, Actionable mode) {
        if (stack.isEmpty()) {
            return stack;
        }

        MEStorage storage = getStorage(grid);
        if (storage == null) {
            return stack;
        }

        AEItemKey key = AEItemKey.of(stack);
        if (key == null) {
            return stack;
        }

        long inserted = storage.insert(key, stack.getCount(), mode, source);
        if (inserted <= 0) {
            return stack;
        }

        int remaining = (int) (stack.getCount() - inserted);
        if (remaining <= 0) {
            return ItemStack.EMPTY;
        }

        ItemStack remainder = stack.copy();
        remainder.setCount(remaining);
        return remainder;
    }

    public static boolean isCraftable(@Nullable IGrid grid, @NotNull ItemStack stack) {
        ICraftingService craftingService = getCraftingService(grid);
        if (craftingService == null || craftingService.getCpus().isEmpty()) {
            return false;
        }

        AEItemKey key = AEItemKey.of(stack);
        if (key == null) {
            return false;
        }

        return craftingService.isCraftable(key);
    }

    private static int getMaxCraftDepth() {
        return com.ae2colonies.config.AE2ColoniesConfig.MAX_CRAFT_DEPTH.get();
    }

    public static boolean canCraft(@Nullable IGrid grid, @NotNull ItemStack stack, long amountNeeded) {
        if (grid == null || stack.isEmpty() || amountNeeded <= 0) {
            return false;
        }

        if (!isNetworkPowered(grid)) {
            return false;
        }

        ICraftingService craftingService = getCraftingService(grid);
        if (craftingService == null || craftingService.getCpus().isEmpty()) {
            return false;
        }

        AEItemKey key = AEItemKey.of(stack);
        if (key == null) {
            return false;
        }

        var patterns = craftingService.getCraftingFor(key);
        if (patterns.isEmpty()) {
            AE2Colonies.LOGGER.info("canCraft: no patterns found for {} (AEItemKey: {})", stack, key);
            return false;
        }

        MEStorage storage = getStorage(grid);
        if (storage == null) {
            return false;
        }

        Set<AEKey> visited = new HashSet<>();
        Map<AEKey, Long> simulatedUsage = new HashMap<>();

        for (var pattern : patterns) {
            Map<AEKey, Long> snapshot = new HashMap<>(simulatedUsage);
            visited.clear();
            visited.add(key);

            if (hasCraftingIngredients(grid, storage, craftingService, pattern, amountNeeded, 0, visited, simulatedUsage)) {
                return true;
            }
            simulatedUsage = snapshot;
        }

        return false;
    }

    @NotNull
    public static List<ItemStack> findMissingIngredients(@Nullable IGrid grid, @NotNull ItemStack stack, long amountNeeded) {
        return findMissingIngredients(grid, stack, amountNeeded, null);
    }

    @NotNull
    public static List<ItemStack> findMissingIngredients(
            @Nullable IGrid grid,
            @NotNull ItemStack stack,
            long amountNeeded,
            @Nullable Predicate<ItemStack> canColonyProvide
    ) {
        if (grid == null || stack.isEmpty() || amountNeeded <= 0) {
            return Collections.emptyList();
        }

        if (!isNetworkPowered(grid)) {
            return Collections.emptyList();
        }

        ICraftingService craftingService = getCraftingService(grid);
        if (craftingService == null || craftingService.getCpus().isEmpty()) {
            return Collections.emptyList();
        }

        AEItemKey key = AEItemKey.of(stack);
        if (key == null) {
            return Collections.emptyList();
        }

        var patterns = craftingService.getCraftingFor(key);
        if (patterns.isEmpty()) {
            return Collections.emptyList();
        }

        MEStorage storage = getStorage(grid);
        if (storage == null) {
            return Collections.emptyList();
        }

        Set<AEKey> visited = new HashSet<>();
        Map<AEKey, Long> simulatedUsage = new HashMap<>();
        List<ItemStack> bestMissing = null;
        int bestTotalMissingCount = Integer.MAX_VALUE;
        boolean bestAllColonyProvidable = false;

        for (var pattern : patterns) {
            List<ItemStack> missing = new ArrayList<>();
            visited.clear();
            visited.add(key);
            simulatedUsage.clear();

            collectMissingIngredients(grid, storage, craftingService, pattern, amountNeeded, 0, visited, simulatedUsage, missing, canColonyProvide);
            if (missing.isEmpty()) {
                return Collections.emptyList();
            }
            int totalMissingCount = 0;
            boolean allColonyProvidable = canColonyProvide != null;
            for (ItemStack s : missing) {
                totalMissingCount += s.getCount();
                if (allColonyProvidable && !canColonyProvide.test(s)) {
                    allColonyProvidable = false;
                }
            }
            if (bestMissing == null
                    || (allColonyProvidable && !bestAllColonyProvidable)
                    || (allColonyProvidable == bestAllColonyProvidable && totalMissingCount < bestTotalMissingCount)) {
                bestMissing = missing;
                bestTotalMissingCount = totalMissingCount;
                bestAllColonyProvidable = allColonyProvidable;
            }
        }

        return bestMissing != null ? bestMissing : Collections.emptyList();
    }

    private static void collectMissingIngredients(
            IGrid grid,
            MEStorage storage,
            ICraftingService craftingService,
            IPatternDetails pattern,
            long amountNeeded,
            int depth,
            Set<AEKey> visited,
            Map<AEKey, Long> simulatedUsage,
            List<ItemStack> missingAccumulator,
            @Nullable Predicate<ItemStack> canColonyProvide
    ) {
        if (pattern == null || amountNeeded <= 0 || depth > getMaxCraftDepth()) {
            return;
        }

        GenericStack primaryOutput = pattern.getPrimaryOutput();
        if (primaryOutput == null || primaryOutput.amount() <= 0) {
            return;
        }

        long outputAmount = primaryOutput.amount();
        long batches = (amountNeeded + outputAmount - 1) / outputAmount;

        IPatternDetails.IInput[] inputs = pattern.getInputs();
        if (inputs == null || inputs.length == 0) {
            return;
        }

        for (IPatternDetails.IInput input : inputs) {
            GenericStack[] possibles = input.getPossibleInputs();
            if (possibles == null || possibles.length == 0) {
                continue;
            }
            long neededPerBatch = input.getMultiplier();
            long totalNeeded = neededPerBatch * batches;

            boolean satisfied = false;
            long maxAvailable = 0;
            AEItemKey bestPossibleKey = null;

            for (GenericStack possible : possibles) {
                if (possible == null || possible.what() == null) continue;
                if (possible.what() instanceof AEItemKey itemKey) {
                    long alreadyUsed = simulatedUsage.getOrDefault(itemKey, 0L);
                    long totalInStorage = storage.extract(itemKey, Long.MAX_VALUE, Actionable.SIMULATE, IActionSource.empty());
                    long available = Math.max(0, totalInStorage - alreadyUsed);

                    if (bestPossibleKey == null
                            || available > maxAvailable
                            || (available == maxAvailable && !craftingService.isCraftable(bestPossibleKey) && craftingService.isCraftable(itemKey))) {
                        bestPossibleKey = itemKey;
                        maxAvailable = available;
                    }
                    if (available >= totalNeeded) {
                        simulatedUsage.put(itemKey, alreadyUsed + totalNeeded);
                        satisfied = true;
                        break;
                    }
                }
            }

            if (satisfied) {
                continue;
            }

            long remainingShortfall = totalNeeded - maxAvailable;
            boolean subCrafted = false;

            if (depth < getMaxCraftDepth() && bestPossibleKey != null && !visited.contains(bestPossibleKey) && craftingService.isCraftable(bestPossibleKey)) {
                var subPatterns = craftingService.getCraftingFor(bestPossibleKey);
                if (!subPatterns.isEmpty()) {
                    visited.add(bestPossibleKey);
                    for (var subPattern : subPatterns) {
                        Map<AEKey, Long> branchSnapshot = new HashMap<>(simulatedUsage);
                        if (maxAvailable > 0) {
                            branchSnapshot.put(bestPossibleKey, simulatedUsage.getOrDefault(bestPossibleKey, 0L) + maxAvailable);
                        }

                        if (hasCraftingIngredients(grid, storage, craftingService, subPattern, remainingShortfall, depth + 1, visited, branchSnapshot)) {
                            simulatedUsage.clear();
                            simulatedUsage.putAll(branchSnapshot);
                            subCrafted = true;
                            break;
                        }
                    }
                    if (!subCrafted) {
                        Map<AEKey, Long> subSnapshot = new HashMap<>(simulatedUsage);
                        if (maxAvailable > 0) {
                            subSnapshot.put(bestPossibleKey, simulatedUsage.getOrDefault(bestPossibleKey, 0L) + maxAvailable);
                        }
                        List<ItemStack> subMissing = new ArrayList<>();
                        collectMissingIngredients(grid, storage, craftingService, subPatterns.iterator().next(), remainingShortfall, depth + 1, visited, subSnapshot, subMissing, canColonyProvide);

                        boolean preferIntermediateFromColony = false;
                        if (canColonyProvide != null && !subMissing.isEmpty()) {
                            boolean subProvidable = subMissing.stream().allMatch(canColonyProvide);
                            if (!subProvidable) {
                                int checkCount = (int) Math.min(remainingShortfall, bestPossibleKey.getItem().getDefaultMaxStackSize());
                                if (canColonyProvide.test(bestPossibleKey.toStack(Math.max(1, checkCount)))) {
                                    preferIntermediateFromColony = true;
                                }
                            }
                        }

                        if (!preferIntermediateFromColony) {
                            simulatedUsage.clear();
                            simulatedUsage.putAll(subSnapshot);
                            missingAccumulator.addAll(subMissing);
                            subCrafted = true;
                        }
                    }
                    visited.remove(bestPossibleKey);
                }
            }

            if (!subCrafted && bestPossibleKey != null) {
                if (maxAvailable > 0) {
                    simulatedUsage.put(bestPossibleKey, simulatedUsage.getOrDefault(bestPossibleKey, 0L) + maxAvailable);
                }
                int maxStack = bestPossibleKey.getItem().getDefaultMaxStackSize();
                long toAdd = remainingShortfall;
                while (toAdd > 0) {
                    int chunkSize = (int) Math.min(toAdd, maxStack);
                    missingAccumulator.add(bestPossibleKey.toStack(chunkSize));
                    toAdd -= chunkSize;
                }
            }
        }
    }

    private static boolean hasCraftingIngredients(
            IGrid grid,
            MEStorage storage,
            ICraftingService craftingService,
            IPatternDetails pattern,
            long amountNeeded,
            int depth,
            Set<AEKey> visited,
            Map<AEKey, Long> simulatedUsage
    ) {
        if (pattern == null || amountNeeded <= 0 || depth > getMaxCraftDepth()) {
            return false;
        }

        GenericStack primaryOutput = pattern.getPrimaryOutput();
        if (primaryOutput == null || primaryOutput.amount() <= 0) {
            return false;
        }

        long outputAmount = primaryOutput.amount();
        long batches = (amountNeeded + outputAmount - 1) / outputAmount;

        IPatternDetails.IInput[] inputs = pattern.getInputs();
        if (inputs == null || inputs.length == 0) {
            return true;
        }

        for (IPatternDetails.IInput input : inputs) {
            GenericStack[] possibles = input.getPossibleInputs();
            if (possibles == null || possibles.length == 0) {
                return false; // Input has no satisfiable alternatives → recipe can't be fulfilled
            }
            long neededPerBatch = input.getMultiplier();
            long totalNeeded = neededPerBatch * batches;

            boolean inputSatisfied = false;
            for (GenericStack possible : possibles) {
                if (possible == null || possible.what() == null) {
                    continue;
                }
                AEKey inputKey = possible.what();

                long alreadyUsed = simulatedUsage.getOrDefault(inputKey, 0L);
                long totalInStorage = storage.extract(inputKey, Long.MAX_VALUE, Actionable.SIMULATE, IActionSource.empty());
                long available = Math.max(0, totalInStorage - alreadyUsed);

                if (available >= totalNeeded) {
                    simulatedUsage.put(inputKey, alreadyUsed + totalNeeded);
                    inputSatisfied = true;
                    break;
                }

                // If available is less than totalNeeded, check if we can sub-craft the remainder (up to MAX_CRAFT_DEPTH)
                if (depth < getMaxCraftDepth() && !visited.contains(inputKey) && craftingService.isCraftable(inputKey)) {
                    long stillNeeded = totalNeeded - available;
                    var subPatterns = craftingService.getCraftingFor(inputKey);
                    if (!subPatterns.isEmpty()) {
                        visited.add(inputKey);
                        for (var subPattern : subPatterns) {
                            Map<AEKey, Long> branchSnapshot = new HashMap<>(simulatedUsage);
                            if (available > 0) {
                                branchSnapshot.put(inputKey, alreadyUsed + available);
                            }

                            if (hasCraftingIngredients(grid, storage, craftingService, subPattern, stillNeeded, depth + 1, visited, branchSnapshot)) {
                                simulatedUsage.clear();
                                simulatedUsage.putAll(branchSnapshot);
                                inputSatisfied = true;
                                break;
                            }
                        }
                        visited.remove(inputKey);
                        if (inputSatisfied) {
                            break;
                        }
                    }
                }
            }

            if (!inputSatisfied) {
                return false;
            }
        }

        return true;
    }

    public static Future<ICraftingPlan> requestCraftingCalculation(
            @NotNull Level level,
            @Nullable IGrid grid,
            @NotNull ICraftingRequester requester,
            @NotNull ItemStack stack,
            long amount
    ) {
        ICraftingService craftingService = getCraftingService(grid);
        if (craftingService == null) {
            return null;
        }

        AEItemKey key = AEItemKey.of(stack);
        if (key == null) {
            return null;
        }

        // ICraftingSimulationRequester provides the action source for the crafting simulation
        appeng.api.networking.crafting.ICraftingSimulationRequester simRequester = () ->
                IActionSource.ofMachine(requester);

        return craftingService.beginCraftingCalculation(
                level,
                simRequester,
                key,
                amount,
                CalculationStrategy.REPORT_MISSING_ITEMS
        );
    }

    public static ICraftingSubmitResult submitCraftingJob(
            @Nullable IGrid grid,
            @NotNull ICraftingPlan plan,
            @NotNull ICraftingRequester requester,
            @NotNull IActionSource source
    ) {
        ICraftingService craftingService = getCraftingService(grid);
        if (craftingService == null) {
            return null;
        }

        return craftingService.submitJob(plan, requester, null, false, source);
    }
}
