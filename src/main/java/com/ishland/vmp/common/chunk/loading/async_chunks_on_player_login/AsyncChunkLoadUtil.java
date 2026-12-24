package com.ishland.vmp.common.chunk.loading.async_chunks_on_player_login;

import com.ibm.asyncutil.locks.AsyncSemaphore;
import com.ibm.asyncutil.locks.FairAsyncSemaphore;
import com.ishland.vmp.mixins.access.IServerChunkManager;
import com.ishland.vmp.mixins.access.IThreadedAnvilChunkStorage;
import com.mojang.datafixers.util.Either;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerTask;
import net.minecraft.server.world.ChunkHolder;
import net.minecraft.server.world.ChunkTicketManager;
import net.minecraft.server.world.ChunkTicketType;
import net.minecraft.server.world.ServerChunkManager;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Unit;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkStatus;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;

public class AsyncChunkLoadUtil {

    private static final ChunkTicketType<Unit> ASYNC_CHUNK_LOAD = ChunkTicketType.create("vmp_async_chunk_load", (unit, unit2) -> 0);

    // Per server, because permits of loads that are pending while a singleplayer world closes may never be released.
    private static final Map<MinecraftServer, AsyncSemaphore> SEMAPHORES = Collections.synchronizedMap(new WeakHashMap<>());

    static AsyncSemaphore getSemaphore(MinecraftServer server) {
        return SEMAPHORES.computeIfAbsent(server, unused -> new FairAsyncSemaphore(12));
    }

    /**
     * Always queues tasks to the server thread. {@link MinecraftServer#execute(Runnable)} runs them right away
     * when called from the server thread, possibly in the middle of a ticket update, and on whichever thread
     * it is called from once the server has stopped, which races with the world being unloaded.
     */
    public static Executor queueTo(MinecraftServer server) {
        return runnable -> server.send(new ServerTask(0, runnable));
    }

    public static CompletableFuture<Either<Chunk, ChunkHolder.Unloaded>> scheduleChunkLoad(ServerWorld world, ChunkPos pos) {
        return scheduleChunkLoadWithRadius(world, pos, 3);
    }

    public static CompletableFuture<Either<Chunk, ChunkHolder.Unloaded>> scheduleChunkLoadWithRadius(ServerWorld world, ChunkPos pos, int radius) {
        return scheduleChunkLoadWithLevel(world, pos, 33 - radius);
    }

    public static CompletableFuture<Either<Chunk, ChunkHolder.Unloaded>> scheduleChunkLoadToStatus(ServerWorld world, ChunkPos pos, ChunkStatus status) {
        return scheduleChunkLoadWithLevel(world, pos, 33 + ChunkStatus.getDistanceFromFull(status));
    }

    public static CompletableFuture<Either<Chunk, ChunkHolder.Unloaded>> scheduleChunkLoadWithLevel(ServerWorld world, ChunkPos pos, int level) {
        final ServerChunkManager chunkManager = world.getChunkManager();
        final ChunkTicketManager ticketManager = ((IServerChunkManager) chunkManager).getTicketManager();

        final AsyncSemaphore semaphore = getSemaphore(world.getServer());

        final CompletableFuture<Either<Chunk, ChunkHolder.Unloaded>> future = semaphore.acquire()
                .toCompletableFuture()
                .thenComposeAsync(unused -> {
                    if (world.getServer().isStopped()) { // loading chunks that are being unloaded breaks saving them
                        throw new CancellationException("Server stopped");
                    }
                    ticketManager.addTicketWithLevel(ASYNC_CHUNK_LOAD, pos, level, Unit.INSTANCE);
                    ((IServerChunkManager) chunkManager).invokeTick();
                    final ChunkHolder chunkHolder = ((IThreadedAnvilChunkStorage) chunkManager.threadedAnvilChunkStorage).invokeGetCurrentChunkHolder(pos.toLong());
                    if (chunkHolder == null) {
                        throw new IllegalStateException("Chunk not there when requested");
                    }
                    final ChunkHolder.LevelType levelType = ChunkHolder.getLevelType(level);
                    return switch (levelType) {
                        case INACCESSIBLE -> chunkHolder.getChunkAt(ChunkHolder.getTargetStatusForLevel(level), world.getChunkManager().threadedAnvilChunkStorage);
                        case BORDER -> chunkHolder.getAccessibleFuture().thenApply(either -> either.mapLeft(Function.identity()));
                        case TICKING -> chunkHolder.getTickingFuture().thenApply(either -> either.mapLeft(Function.identity()));
                        case ENTITY_TICKING -> chunkHolder.getEntityTickingFuture().thenApply(either -> either.mapLeft(Function.identity()));
                    };
                }, queueTo(world.getServer()));
        future.whenComplete((unused, throwable) -> semaphore.release());
        future.whenCompleteAsync((unused, throwable) -> {
            if (throwable != null && !world.getServer().isStopped()) throwable.printStackTrace();
            ticketManager.removeTicketWithLevel(ASYNC_CHUNK_LOAD, pos, level, Unit.INSTANCE);
        }, queueTo(world.getServer()));
        return future;
    }

    private static final ThreadLocal<Boolean> isRespawnChunkLoadFinished = ThreadLocal.withInitial(() -> false);

    public static void setIsRespawnChunkLoadFinished(boolean value) {
        isRespawnChunkLoadFinished.set(value);
    }

    public static boolean isRespawnChunkLoadFinished() {
        return isRespawnChunkLoadFinished.get();
    }

}
