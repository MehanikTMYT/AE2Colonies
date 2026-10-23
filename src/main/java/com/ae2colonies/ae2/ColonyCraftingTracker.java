package com.ae2colonies.ae2;

import appeng.api.networking.crafting.ICraftingLink;
import appeng.crafting.CraftingLink;
import com.google.common.collect.ImmutableSet;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class ColonyCraftingTracker {

    public static class CraftingJobInfo {
        private final ICraftingLink link;
        private final String tokenString;
        private final ItemStack stack;
        private final long amountRequested;
        private long amountCrafted;
        private final String requesterName;
        private final long startTime;
        private boolean finished;
        private boolean canceled;

        public CraftingJobInfo(
                ICraftingLink link,
                String tokenString,
                ItemStack stack,
                long amountRequested,
                String requesterName
        ) {
            this.link = link;
            this.tokenString = tokenString;
            this.stack = stack;
            this.amountRequested = amountRequested;
            this.amountCrafted = 0;
            this.requesterName = requesterName;
            this.startTime = System.currentTimeMillis();
            this.finished = false;
            this.canceled = false;
        }

        public ICraftingLink getLink() {
            return link;
        }

        public String getTokenString() {
            return tokenString;
        }

        public ItemStack getStack() {
            return stack;
        }

        public long getAmountRequested() {
            return amountRequested;
        }

        public long getAmountCrafted() {
            return amountCrafted;
        }

        public void addCrafted(long amount) {
            this.amountCrafted += amount;
        }

        public String getRequesterName() {
            return requesterName;
        }

        public long getStartTime() {
            return startTime;
        }

        public boolean isFinished() {
            return finished || (link != null && link.isDone());
        }

        public void setFinished(boolean finished) {
            this.finished = finished;
        }

        public boolean isCanceled() {
            return canceled || (link != null && link.isCanceled());
        }

        public void setCanceled(boolean canceled) {
            this.canceled = canceled;
        }

        public CompoundTag writeToNBT(HolderLookup.Provider provider) {
            CompoundTag tag = new CompoundTag();
            if (link != null) {
                // PORT(26.1): CraftingLink persists through ValueIO; keep it as the same nested "Link" compound
                var linkOut = net.minecraft.world.level.storage.TagValueOutput.createWithContext(net.minecraft.util.ProblemReporter.DISCARDING, provider);
                link.writeToNBT(linkOut);
                tag.put("Link", linkOut.buildResult());
            }
            tag.putString("Token", tokenString);
            if (!stack.isEmpty()) tag.put("Stack", ItemStack.CODEC.encodeStart(provider.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE), stack).getOrThrow());
            tag.putLong("Requested", amountRequested);
            tag.putLong("Crafted", amountCrafted);
            tag.putString("Requester", requesterName);
            tag.putLong("StartTime", startTime);
            tag.putBoolean("Finished", finished);
            tag.putBoolean("Canceled", canceled);
            return tag;
        }

        public static CraftingJobInfo readFromNBT(CompoundTag tag, HolderLookup.Provider provider, appeng.api.networking.crafting.ICraftingRequester requester) {
            ICraftingLink link = null;
            if (tag.contains("Link")) {
                link = new CraftingLink(net.minecraft.world.level.storage.TagValueInput.create(net.minecraft.util.ProblemReporter.DISCARDING, provider, tag.getCompoundOrEmpty("Link")), requester);
            }
            String token = tag.getStringOr("Token", "");
            ItemStack stack = tag.get("Stack") == null ? ItemStack.EMPTY : ItemStack.OPTIONAL_CODEC.parse(provider.createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE), tag.get("Stack")).result().orElse(ItemStack.EMPTY);
            long requested = tag.getLongOr("Requested", 0L);
            long crafted = tag.getLongOr("Crafted", 0L);
            String reqName = tag.getStringOr("Requester", "");
            CraftingJobInfo info = new CraftingJobInfo(link, token, stack, requested, reqName);
            info.amountCrafted = crafted;
            info.finished = tag.getBooleanOr("Finished", false);
            info.canceled = tag.getBooleanOr("Canceled", false);
            return info;
        }
    }

    private final Map<UUID, CraftingJobInfo> jobsByLinkId = new ConcurrentHashMap<>();
    private final Map<String, CraftingJobInfo> jobsByToken = new ConcurrentHashMap<>();

    public void trackJob(
            @NotNull ICraftingLink link,
            @NotNull String tokenString,
            @NotNull ItemStack stack,
            long amount,
            @NotNull String requesterName
    ) {
        CraftingJobInfo info = new CraftingJobInfo(link, tokenString, stack, amount, requesterName);
        jobsByLinkId.put(link.getCraftingID(), info);
        jobsByToken.put(tokenString, info);
    }

    @Nullable
    public CraftingJobInfo getJobByLink(@Nullable ICraftingLink link) {
        if (link == null) {
            return null;
        }
        return jobsByLinkId.get(link.getCraftingID());
    }

    @Nullable
    public CraftingJobInfo getJobByToken(@NotNull String tokenString) {
        return jobsByToken.get(tokenString);
    }

    public void onCrafted(@NotNull ICraftingLink link, long amount) {
        CraftingJobInfo info = getJobByLink(link);
        if (info != null) {
            info.addCrafted(amount);
        }
    }

    public void onJobComplete(@NotNull ICraftingLink link) {
        CraftingJobInfo info = getJobByLink(link);
        if (info != null) {
            info.setFinished(true);
        }
        removeJob(link);
    }

    public void onJobCanceled(@NotNull ICraftingLink link) {
        CraftingJobInfo info = getJobByLink(link);
        if (info != null) {
            info.setCanceled(true);
        }
        removeJob(link);
    }

    public void removeJob(@NotNull ICraftingLink link) {
        CraftingJobInfo info = jobsByLinkId.remove(link.getCraftingID());
        if (info != null) {
            jobsByToken.remove(info.getTokenString());
        }
    }

    private void cleanupFinishedJobs() {
        for (CraftingJobInfo info : new ArrayList<>(jobsByLinkId.values())) {
            if (info.isFinished() || info.isCanceled()) {
                if (info.getLink() != null) {
                    jobsByLinkId.remove(info.getLink().getCraftingID());
                }
                jobsByToken.remove(info.getTokenString());
            }
        }
    }

    public ImmutableSet<ICraftingLink> getRequestedJobs() {
        cleanupFinishedJobs();
        ImmutableSet.Builder<ICraftingLink> builder = ImmutableSet.builder();
        for (CraftingJobInfo info : jobsByLinkId.values()) {
            if (!info.isFinished() && !info.isCanceled() && info.getLink() != null) {
                builder.add(info.getLink());
            }
        }
        return builder.build();
    }

    public List<CraftingJobInfo> getActiveJobs() {
        cleanupFinishedJobs();
        List<CraftingJobInfo> list = new ArrayList<>();
        for (CraftingJobInfo info : jobsByLinkId.values()) {
            if (!info.isFinished() && !info.isCanceled()) {
                list.add(info);
            }
        }
        return Collections.unmodifiableList(list);
    }

    public boolean cancelJob(int index) {
        List<CraftingJobInfo> active = getActiveJobs();
        if (index < 0 || index >= active.size()) return false;
        CraftingJobInfo job = active.get(index);
        job.setCanceled(true);
        if (job.getLink() != null) {
            job.getLink().cancel();
            removeJob(job.getLink());
        } else {
            jobsByToken.remove(job.getTokenString());
        }
        return true;
    }

    public void writeToNBT(CompoundTag tag, HolderLookup.Provider provider) {
        cleanupFinishedJobs();
        ListTag list = new ListTag();
        for (CraftingJobInfo info : jobsByLinkId.values()) {
            if (!info.isFinished() && !info.isCanceled()) {
                list.add(info.writeToNBT(provider));
            }
        }
        tag.put("ColonyCraftingJobs", list);
    }

    public void readFromNBT(CompoundTag tag, HolderLookup.Provider provider, appeng.api.networking.crafting.ICraftingRequester requester) {
        jobsByLinkId.clear();
        jobsByToken.clear();
        if (tag.contains("ColonyCraftingJobs")) {
            ListTag list = tag.getListOrEmpty("ColonyCraftingJobs");
            for (int i = 0; i < list.size(); i++) {
                CraftingJobInfo info = CraftingJobInfo.readFromNBT(list.getCompoundOrEmpty(i), provider, requester);
                if (!info.isFinished() && !info.isCanceled()) {
                    if (info.getLink() != null) {
                        jobsByLinkId.put(info.getLink().getCraftingID(), info);
                    }
                    jobsByToken.put(info.getTokenString(), info);
                }
            }
        }
    }
}
