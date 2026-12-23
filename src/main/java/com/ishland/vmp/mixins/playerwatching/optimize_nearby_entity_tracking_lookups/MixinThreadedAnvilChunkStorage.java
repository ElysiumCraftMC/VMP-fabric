package com.ishland.vmp.mixins.playerwatching.optimize_nearby_entity_tracking_lookups;

import com.ishland.vmp.common.playerwatching.NearbyEntityTracking;
import com.ishland.vmp.mixins.access.IThreadedAnvilChunkStorageEntityTracker;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import net.minecraft.entity.Entity;
import net.minecraft.server.ServerTask;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.server.world.ThreadedAnvilChunkStorage;
import net.minecraft.util.thread.ThreadExecutor;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(ThreadedAnvilChunkStorage.class)
public abstract class MixinThreadedAnvilChunkStorage {

    @Shadow
    @Final
    private Int2ObjectMap<ThreadedAnvilChunkStorage.EntityTracker> entityTrackers;
    @Shadow @Final private ThreadedAnvilChunkStorage.TicketManager ticketManager;
    @Shadow @Final private ThreadExecutor<Runnable> mainThreadExecutor;
    @Shadow @Final private ServerWorld world;
    @Shadow @Final private static Logger LOGGER;

    @Shadow protected abstract void loadEntity(Entity entity);
    @Shadow protected abstract void unloadEntity(Entity entity);

    @Unique
    private final NearbyEntityTracking nearbyEntityTracking = new NearbyEntityTracking();

    // The tracking data isn't thread safe, and damage caused by another thread crashes the server much later.
    @Inject(method = "loadEntity", at = @At("HEAD"), cancellable = true)
    private void loadEntityOnServerThread(Entity entity, CallbackInfo ci) {
        if (this.mainThreadExecutor.isOnThread()) return;
        ci.cancel();
        LOGGER.error("Entity {} was added to the world outside of the server thread, this is a bug in the mod doing it", entity, new Throwable());
        this.world.getServer().send(new ServerTask(0, () -> {
            if (this.world.getEntityById(entity.getId()) == entity && !this.entityTrackers.containsKey(entity.getId())) {
                this.loadEntity(entity);
            }
        }));
    }

    @Inject(method = "unloadEntity", at = @At("HEAD"), cancellable = true)
    private void unloadEntityOnServerThread(Entity entity, CallbackInfo ci) {
        if (this.mainThreadExecutor.isOnThread()) return;
        ci.cancel();
        LOGGER.error("Entity {} was removed from the world outside of the server thread, this is a bug in the mod doing it", entity, new Throwable());
        this.world.getServer().send(new ServerTask(0, () -> {
            final ThreadedAnvilChunkStorage.EntityTracker tracker = this.entityTrackers.get(entity.getId());
            if (tracker != null && ((IThreadedAnvilChunkStorageEntityTracker) tracker).getEntity() == entity
                    && (entity.isRemoved() || this.world.getEntityById(entity.getId()) != entity)) {
                this.unloadEntity(entity);
            }
        }));
    }

    @Redirect(method = "loadEntity", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ThreadedAnvilChunkStorage$EntityTracker;updateTrackedStatus(Ljava/util/List;)V"))
    private void redirectUpdateOnAddEntity(ThreadedAnvilChunkStorage.EntityTracker instance, List<ServerPlayerEntity> players) {
        if (((IThreadedAnvilChunkStorageEntityTracker) instance).getEntity() instanceof ServerPlayerEntity player) {
            this.nearbyEntityTracking.addPlayer(player);
        }
        this.nearbyEntityTracking.addEntityTracker(instance);
    }

    @Redirect(method = "loadEntity", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private <T> ObjectCollection<T> nullifyTrackerListOnAddEntity(Int2ObjectMap<T> instance) {
        if (this.entityTrackers == instance) return Int2ObjectMaps.<T>emptyMap().values();
        else return instance.values();
    }

    @Redirect(method = "unloadEntity", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private <T> ObjectCollection<T> nullifyTrackerListOnRemoveEntity(Int2ObjectMap<T> instance) {
        if (this.entityTrackers == instance) return Int2ObjectMaps.<T>emptyMap().values();
        else return instance.values();
    }

    @Redirect(method = "unloadEntity", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ThreadedAnvilChunkStorage$EntityTracker;stopTracking()V"))
    private void redirectUpdateOnRemoveEntity(ThreadedAnvilChunkStorage.EntityTracker instance) {
        if (((IThreadedAnvilChunkStorageEntityTracker) instance).getEntity() instanceof ServerPlayerEntity player) {
            this.nearbyEntityTracking.removePlayer(player);
        }
        this.nearbyEntityTracking.removeEntityTracker(instance);
        instance.stopTracking();
    }

    @Redirect(method = "updatePosition", at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"))
    private <T> ObjectCollection<T> redirectTrackersOnUpdatePosition(Int2ObjectMap<T> instance, ServerPlayerEntity player) {
        if (this.entityTrackers != instance) {
            return instance.values();
        } else {
            return Int2ObjectMaps.<T>emptyMap().values(); // nullify, already handled in tick call
        }
    }

    /**
     * @author ishland
     * @reason use nearby tracker lookup
     */
    @Overwrite
    public void tickEntityMovement() {
        try {
            this.nearbyEntityTracking.tick(this.ticketManager);
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

}
