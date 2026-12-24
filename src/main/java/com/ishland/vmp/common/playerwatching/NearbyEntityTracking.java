package com.ishland.vmp.common.playerwatching;

import com.ishland.vmp.common.config.Config;
import com.ishland.vmp.common.maps.AreaMap;
import com.ishland.vmp.common.playerwatching.compat.EntityPositionTransformer;
import com.ishland.vmp.common.util.SimpleObjectPool;
import com.ishland.vmp.mixins.access.IThreadedAnvilChunkStorageEntityTracker;
import it.unimi.dsi.fastutil.longs.Long2ObjectFunction;
import it.unimi.dsi.fastutil.objects.Object2ObjectFunction;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import it.unimi.dsi.fastutil.objects.Reference2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2LongMap;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.entity.Entity;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ThreadedAnvilChunkStorage;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;
import java.util.Map.Entry;
import java.util.Set;

public class NearbyEntityTracking {

    private static final EntityPositionTransformer[] transformers;

    static {
        List<EntityPositionTransformer> list = new ArrayList<>();
        if (FabricLoader.getInstance().isModLoaded("valkyrienskies")) {
            System.out.println("ValkyrienSkies detected, applying compatibility patch");
            try {
                list.add((EntityPositionTransformer)
                        Class.forName("com.ishland.vmp.common.playerwatching.compat.ValkyrienSkies2ShipPositionTransformer")
                                .getDeclaredConstructor().newInstance());
            } catch (Throwable t) {
                t.printStackTrace();
            }
        }
        transformers = list.toArray(EntityPositionTransformer[]::new);
    }

    public static void init() {
        // intentionally empty
    }

    private final SimpleObjectPool<ReferenceLinkedOpenHashSet<?>> pooledHashSets =
            new SimpleObjectPool<>(unused -> new ReferenceLinkedOpenHashSet<>(),
                    ReferenceLinkedOpenHashSet::clear,
                    ts -> {
                        ts.clear();
                        ts.trim(4);
                    },
                    8192
            );

    // AreaMap implementation for long-lived entities
    private final AreaMap<ThreadedAnvilChunkStorage.EntityTracker> areaMap = new AreaMap<>();

    private final Reference2ReferenceLinkedOpenHashMap<ServerPlayerEntity, ReferenceLinkedOpenHashSet<ThreadedAnvilChunkStorage.EntityTracker>> playerTrackers = new Reference2ReferenceLinkedOpenHashMap<>();
    private final Reference2LongOpenHashMap<ThreadedAnvilChunkStorage.EntityTracker> tracker2ChunkPos = new Reference2LongOpenHashMap<>();

    // vanilla-like implementation for short-lived entities, tracker to the tick it was added in
    private static final int STAGING_TRACKER_LIFETIME = 200; // 10s
    private final Reference2LongLinkedOpenHashMap<ThreadedAnvilChunkStorage.EntityTracker> stagingTrackers = new Reference2LongLinkedOpenHashMap<>();
    private long ticks = 0L;

    public void addEntityTracker(ThreadedAnvilChunkStorage.EntityTracker tracker) {
        // Players are long-lived, and respawned players reuse the entity id of the old one, which must be gone
        // from everyone's client before the new one gets sent.
        if (Config.OPTIMIZED_ENTITY_TRACKING_USE_STAGING_AREA
                && !(((IThreadedAnvilChunkStorageEntityTracker) tracker).getEntity() instanceof ServerPlayerEntity)) {
            this.stagingTrackers.putAndMoveToLast(tracker, this.ticks);
            this.updateAllPlayers(tracker);
        } else {
            this.addEntityTrackerAreaMap(tracker);
        }
    }

    private void addEntityTrackerAreaMap(ThreadedAnvilChunkStorage.EntityTracker tracker) {
        final ChunkPos pos = getEntityChunkPos(((IThreadedAnvilChunkStorageEntityTracker) tracker).getEntity());
        this.areaMap.add(
                tracker,
                pos.x,
                pos.z,
                getChunkViewDistance(tracker)
        );
        this.tracker2ChunkPos.put(tracker, pos.toLong());
    }

    public void removeEntityTracker(ThreadedAnvilChunkStorage.EntityTracker tracker) {
        if (this.stagingTrackers.containsKey(tracker)) {
            this.stagingTrackers.removeLong(tracker);
            return;
        }
        this.areaMap.remove(tracker);
        this.tracker2ChunkPos.removeLong(tracker);
    }

    public void addPlayer(ServerPlayerEntity player) {
        this.playerTrackers.put(player, (ReferenceLinkedOpenHashSet<ThreadedAnvilChunkStorage.EntityTracker>) this.pooledHashSets.alloc());
    }

    public void removePlayer(ServerPlayerEntity player) {
        for (ThreadedAnvilChunkStorage.EntityTracker tracker : this.stagingTrackers.keySet()) {
            tracker.stopTracking(player);
        }

        final ReferenceLinkedOpenHashSet<ThreadedAnvilChunkStorage.EntityTracker> originalTrackers = this.playerTrackers.remove(player);
        if (originalTrackers != null) {
            for (ThreadedAnvilChunkStorage.EntityTracker tracker : originalTrackers) {
                tracker.stopTracking(player);
            }
            this.pooledHashSets.release(originalTrackers);
        }
    }

    private final ReferenceLinkedOpenHashSet<ThreadedAnvilChunkStorage.EntityTracker> trackerTickList = new ReferenceLinkedOpenHashSet<>() {
        @Override
        protected void rehash(int newN) {
            if (this.n < newN) {
                super.rehash(newN);
            }
        }
    };

    private static ChunkPos getEntityChunkPos(Entity entity) {
        Vec3d pos = entity.getPos();
        for (EntityPositionTransformer transformer : transformers) {
            pos = transformer.transform(entity, pos);
        }
        return new ChunkPos(ChunkSectionPos.getSectionCoord(pos.x), ChunkSectionPos.getSectionCoord(pos.z));
    }

    public void tick(ThreadedAnvilChunkStorage.TicketManager ticketManager) {
        this.tickStaging(ticketManager);

        for (Reference2LongMap.Entry<ThreadedAnvilChunkStorage.EntityTracker> entry : this.tracker2ChunkPos.reference2LongEntrySet()) {
            final ChunkPos pos = getEntityChunkPos(((IThreadedAnvilChunkStorageEntityTracker) entry.getKey()).getEntity());
            if (pos.toLong() != entry.getLongValue()) {
                this.areaMap.update(entry.getKey(), pos.x, pos.z, getChunkViewDistance(entry.getKey()));
                entry.setValue(pos.toLong());
            }
        }

        trackerTickList.clear();

        for (var entry : this.playerTrackers.entrySet()) {
            final ServerPlayerEntity player = entry.getKey();
            final Set<ThreadedAnvilChunkStorage.EntityTracker> currentTrackers = this.areaMap.getObjectsInRange(getEntityChunkPos(player).toLong());

            boolean isPlayerPositionUpdated = ((ServerPlayerEntityExtension) player).vmpTracking$isPositionUpdated();
            ((ServerPlayerEntityExtension) player).vmpTracking$updatePosition();

            // update original trackers
            final ReferenceLinkedOpenHashSet<ThreadedAnvilChunkStorage.EntityTracker> trackers = entry.getValue();
            for (ObjectListIterator<ThreadedAnvilChunkStorage.EntityTracker> iterator = trackers.iterator(); iterator.hasNext(); ) {
                ThreadedAnvilChunkStorage.EntityTracker entityTracker = iterator.next();
                if (currentTrackers.contains(entityTracker)) {
                    handleTracker(ticketManager, player, isPlayerPositionUpdated, entityTracker);
                } else {
                    entityTracker.stopTracking(player);
                    iterator.remove();
                }
            }

            // update new trackers
            for (ThreadedAnvilChunkStorage.EntityTracker entityTracker : currentTrackers) {
                if (!trackers.contains(entityTracker)) {
                    handleTracker(ticketManager, player, isPlayerPositionUpdated, entityTracker);
                    trackers.add(entityTracker);
                }
            }
        }
        for (ThreadedAnvilChunkStorage.EntityTracker entityTracker : trackerTickList) {
            ((EntityTrackerExtension) entityTracker).updatePosition();
        }
    }

    private void tickStaging(ThreadedAnvilChunkStorage.TicketManager ticketManager) {
        this.ticks++;
        while (!this.stagingTrackers.isEmpty()
                && this.ticks - this.stagingTrackers.getLong(this.stagingTrackers.firstKey()) >= STAGING_TRACKER_LIFETIME) {
            final ThreadedAnvilChunkStorage.EntityTracker tracker = this.stagingTrackers.firstKey();
            this.stagingTrackers.removeFirstLong();
            this.updateAllPlayers(tracker); // players that moved out of range won't be looked at anymore
            this.addEntityTrackerAreaMap(tracker);
        }

        for (ThreadedAnvilChunkStorage.EntityTracker tracker : this.stagingTrackers.keySet()) {
            tickIfNeeded(ticketManager, tracker);
            this.updateAllPlayers(tracker);
        }
    }

    private void updateAllPlayers(ThreadedAnvilChunkStorage.EntityTracker tracker) {
        for (ServerPlayerEntity player : this.playerTrackers.keySet()) {
            tryUpdateTracker(tracker, player);
        }
    }

    private void handleTracker(ThreadedAnvilChunkStorage.TicketManager ticketManager, ServerPlayerEntity player, boolean isPlayerPositionUpdated, ThreadedAnvilChunkStorage.EntityTracker entityTracker) {
        if (trackerTickList.add(entityTracker)) {
            tickIfNeeded(ticketManager, entityTracker);
        }
        if (isPlayerPositionUpdated || ((EntityTrackerExtension) entityTracker).isPositionUpdated()) {
            tryUpdateTracker(entityTracker, player);
        }
    }

    private static void tryUpdateTracker(ThreadedAnvilChunkStorage.EntityTracker entityTracker, ServerPlayerEntity player) {
        entityTracker.updateTrackedStatus(player);
    }

    // [VanillaCopy] condition from ThreadedAnvilChunkStorage#tickEntityMovement
    private static void tickIfNeeded(ThreadedAnvilChunkStorage.TicketManager ticketManager, ThreadedAnvilChunkStorage.EntityTracker entityTracker) {
        final ChunkSectionPos currentSection = ChunkSectionPos.from(((IThreadedAnvilChunkStorageEntityTracker) entityTracker).getEntity());
        if (!currentSection.equals(((IThreadedAnvilChunkStorageEntityTracker) entityTracker).getTrackedSection())
                || ticketManager.shouldTickEntities(ChunkPos.toLong(currentSection.getSectionX(), currentSection.getSectionZ()))) {
            ((EntityTrackerExtension) entityTracker).tryTick();
        }
    }

    private int getChunkViewDistance(ThreadedAnvilChunkStorage.EntityTracker tracker) {
        return (int) Math.ceil(((IThreadedAnvilChunkStorageEntityTracker) tracker).invokeGetMaxTrackDistance() / 16.0) + 1;
    }

}
