package com.ae2colonies.domum;

import com.ldtteam.domumornamentum.block.IMateriallyTexturedBlock;
import com.ldtteam.domumornamentum.block.IMateriallyTexturedBlockComponent;
import com.ldtteam.domumornamentum.client.model.data.MaterialTextureData;
import com.ldtteam.domumornamentum.recipe.ModRecipeTypes;
import com.ldtteam.domumornamentum.recipe.architectscutter.ArchitectsCutterRecipe;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

public class DomumOrnamentumHelper {

    public static class DOMaterialCost {
        private final List<ItemStack> ingredients;
        private final int yield;

        public DOMaterialCost(List<ItemStack> ingredients, int yield) {
            this.ingredients = ingredients;
            this.yield = yield;
        }

        public List<ItemStack> getIngredients() {
            return ingredients;
        }

        public int getYield() {
            return yield;
        }
    }

    /**
     * Checks whether an ItemStack represents a Domum Ornamentum materially textured block.
     */
    public static boolean isDOBlock(@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        if (stack.getItem() instanceof BlockItem blockItem) {
            return blockItem.getBlock() instanceof IMateriallyTexturedBlock;
        }
        return false;
    }

    /**
     * Returns the IMateriallyTexturedBlock if the stack represents one, or null otherwise.
     */
    @Nullable
    public static IMateriallyTexturedBlock getDOBlock(@Nullable ItemStack stack) {
        if (stack != null && !stack.isEmpty() && stack.getItem() instanceof BlockItem blockItem) {
            if (blockItem.getBlock() instanceof IMateriallyTexturedBlock mtb) {
                return mtb;
            }
        }
        return null;
    }

    /**
     * Computes the raw ingredients required to craft 1 batch of this DO block, as well as the output yield per batch.
     */
    @Nullable
    public static DOMaterialCost getMaterialCost(@Nullable Level level, @NotNull ItemStack stack) {
        IMateriallyTexturedBlock mtb = getDOBlock(stack);
        if (mtb == null) {
            return null;
        }

        BlockItem blockItem = (BlockItem) stack.getItem();
        MaterialTextureData data = MaterialTextureData.readFromItemStack(stack);
        Map<Identifier, Block> textured = data.components();

        List<ItemStack> ingredients = new ArrayList<>();
        Collection<IMateriallyTexturedBlockComponent> components = mtb.getComponents();

        for (IMateriallyTexturedBlockComponent comp : components) {
            Block block = textured.get(comp.getId());
            if ((block == null || block == Blocks.AIR) && !comp.isOptional()) {
                block = comp.getDefault();
            }
            if (block != null && block != Blocks.AIR) {
                Item item = block.asItem();
                if (item != Items.AIR) {
                    ItemStack newIng = new ItemStack(item, 1);
                    boolean merged = false;
                    for (ItemStack existing : ingredients) {
                        if (ItemStack.isSameItemSameComponents(existing, newIng)) {
                            existing.grow(1);
                            merged = true;
                            break;
                        }
                    }
                    if (!merged) {
                        ingredients.add(newIng);
                    }
                }
            }
        }

        if (ingredients.isEmpty()) {
            return null;
        }

        int minYield = Math.max(1, components.size());
        int yield = minYield;
        // PORT(26.1): recipes are server-only (ServerLevel#recipeAccess)
        if (level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            Collection<RecipeHolder<ArchitectsCutterRecipe>> recipes =
                    serverLevel.recipeAccess().recipeMap().byType(ModRecipeTypes.ARCHITECTS_CUTTER.get());
            for (RecipeHolder<ArchitectsCutterRecipe> holder : recipes) {
                if (holder.value().getBlock() == blockItem.getBlock()) {
                    yield = Math.max(minYield, holder.value().getCount());
                    break;
                }
            }
        }

        return new DOMaterialCost(ingredients, yield);
    }

    /**
     * Resolves which input slot (0-indexed into inputItems) provides the material for each component.
     * Supports both positional slots (1 item per slot) and stacked identical materials in a single slot.
     * Returns null if any required component lacks an available BlockItem input.
     */
    @Nullable
    public static int[] resolveComponentInputSlots(
            @NotNull ItemStack template,
            @NotNull List<ItemStack> inputItems
    ) {
        IMateriallyTexturedBlock mtb = getDOBlock(template);
        if (mtb == null) {
            return null;
        }

        List<IMateriallyTexturedBlockComponent> components = new ArrayList<>(mtb.getComponents());
        int compCount = components.size();
        int[] assignedSlot = new int[compCount];
        java.util.Arrays.fill(assignedSlot, -1);

        int[] remainingCounts = new int[inputItems.size()];
        for (int j = 0; j < inputItems.size(); j++) {
            ItemStack s = inputItems.get(j);
            if (s != null && !s.isEmpty() && s.getItem() instanceof BlockItem) {
                remainingCounts[j] = s.getCount();
            }
        }

        // Pass 1: Positional slot match
        for (int i = 0; i < compCount; i++) {
            if (i < inputItems.size() && remainingCounts[i] > 0) {
                assignedSlot[i] = i;
                remainingCounts[i]--;
            }
        }

        MaterialTextureData templateData = MaterialTextureData.readFromItemStack(template);
        Map<Identifier, Block> textured = templateData.components();

        // Pass 2: Fallback to any slot with remaining items (preferring template material match)
        for (int i = 0; i < compCount; i++) {
            if (assignedSlot[i] != -1) {
                continue;
            }
            IMateriallyTexturedBlockComponent comp = components.get(i);
            Block expectedBlock = textured.getOrDefault(comp.getId(), comp.getDefault());

            int matchedSlot = -1;
            if (expectedBlock != null && expectedBlock != Blocks.AIR) {
                for (int j = 0; j < inputItems.size(); j++) {
                    if (remainingCounts[j] > 0 && inputItems.get(j).getItem() instanceof BlockItem inBi) {
                        if (inBi.getBlock() == expectedBlock) {
                            matchedSlot = j;
                            break;
                        }
                    }
                }
            }
            if (matchedSlot == -1) {
                for (int j = 0; j < inputItems.size(); j++) {
                    if (remainingCounts[j] > 0) {
                        matchedSlot = j;
                        break;
                    }
                }
            }

            if (matchedSlot != -1) {
                assignedSlot[i] = matchedSlot;
                remainingCounts[matchedSlot]--;
            } else if (!comp.isOptional()) {
                return null;
            }
        }

        return assignedSlot;
    }

    /**
     * Crafts a result ItemStack given a template DO block and the input ingredient items in slot order.
     */
    @NotNull
    public static ItemStack craftDOBlock(
            @Nullable Level level,
            @NotNull ItemStack template,
            @NotNull List<ItemStack> inputItems
    ) {
        IMateriallyTexturedBlock mtb = getDOBlock(template);
        if (mtb == null) {
            return ItemStack.EMPTY;
        }

        int[] assignedSlots = resolveComponentInputSlots(template, inputItems);
        if (assignedSlots == null) {
            return ItemStack.EMPTY;
        }

        BlockItem blockItem = (BlockItem) template.getItem();
        List<IMateriallyTexturedBlockComponent> components = new ArrayList<>(mtb.getComponents());

        MaterialTextureData.Builder builder = MaterialTextureData.builder();
        int matchedCount = 0;

        for (int i = 0; i < components.size(); i++) {
            IMateriallyTexturedBlockComponent comp = components.get(i);
            int slotIdx = assignedSlots[i];
            ItemStack inStack = (slotIdx >= 0 && slotIdx < inputItems.size()) ? inputItems.get(slotIdx) : ItemStack.EMPTY;

            if (!inStack.isEmpty() && inStack.getItem() instanceof BlockItem inBi) {
                Block b = inBi.getBlock();
                builder.setComponent(comp.getId(), b);
                matchedCount++;
            } else if (!comp.isOptional()) {
                return ItemStack.EMPTY;
            }
        }

        if (matchedCount == 0) {
            return ItemStack.EMPTY;
        }

        int minYield = Math.max(1, components.size());
        int yield = minYield;
        DataComponentPatch patch = DataComponentPatch.EMPTY;

        // PORT(26.1): recipes are server-only (ServerLevel#recipeAccess)
        if (level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            Collection<RecipeHolder<ArchitectsCutterRecipe>> recipes =
                    serverLevel.recipeAccess().recipeMap().byType(ModRecipeTypes.ARCHITECTS_CUTTER.get());
            for (RecipeHolder<ArchitectsCutterRecipe> holder : recipes) {
                if (holder.value().getBlock() == blockItem.getBlock()) {
                    yield = Math.max(minYield, holder.value().getCount());
                    patch = holder.value().getComponentPatch();
                    break;
                }
            }
        }

        ItemStack result = new ItemStack(blockItem.getBlock(), yield);
        builder.writeToItemStack(result);
        if (patch != null && !patch.isEmpty()) {
            result.applyComponents(patch);
        }

        return result;
    }

    /**
     * Synthesizes an exact copy of the requested DO block with the specified count, preserving all texture data.
     */
    @NotNull
    public static ItemStack synthesizeDOBlock(@NotNull ItemStack requestedTemplate, int count) {
        if (!isDOBlock(requestedTemplate)) {
            return ItemStack.EMPTY;
        }
        ItemStack result = requestedTemplate.copy();
        result.setCount(count);
        return result;
    }
}