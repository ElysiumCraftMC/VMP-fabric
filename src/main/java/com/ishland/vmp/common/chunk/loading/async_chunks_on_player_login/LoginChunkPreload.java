package com.ishland.vmp.common.chunk.loading.async_chunks_on_player_login;

import com.google.common.base.Stopwatch;
import com.ibm.asyncutil.locks.AsyncSemaphore;
import com.ishland.vmp.common.config.Config;
import com.ishland.vmp.mixins.access.IServerChunkManager;
import com.ishland.vmp.mixins.access.IThreadedAnvilChunkStorage;
import com.mojang.authlib.GameProfile;
import com.mojang.serialization.Dynamic;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ChunkHolder;
import net.minecraft.server.world.ChunkTicketType;
import net.minecraft.server.world.ServerChunkManager;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Util;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.ChunkSectionPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.dimension.DimensionType;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Loads the chunk a player is about to spawn in while the player is still in the login phase,
 * and keeps it loaded until {@link #release()} is called.
 * <p>
 * Must only be used on the server thread.
 */
public class LoginChunkPreload {

    private static final Logger LOGGER = LoggerFactory.getLogger("VMP LoginChunkPreload");

    // the argument is unique per login so that players sharing a chunk don't drop each other's ticket
    private static final ChunkTicketType<Long> LOGIN_CHUNK = ChunkTicketType.create("vmp_login_chunk", Long::compare);
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final int TICKET_LEVEL = 31;

    // clients and proxies give up after 30 seconds of silence and there are no keepalives in the login phase
    private static final long TIMEOUT_SECONDS = 10;

    private final MinecraftServer server;
    private final String playerName;
    private final long id = NEXT_ID.getAndIncrement();
    private final Stopwatch timing = Stopwatch.createStarted();
    private final CompletableFuture<Void> future;

    private boolean released = false;
    private ServerWorld ticketWorld;
    private ChunkPos ticketPos;

    public LoginChunkPreload(MinecraftServer server, GameProfile profile) {
        this.server = server;
        this.playerName = profile.getName();
        this.future = this.readPlayerData(profile)
                .thenComposeAsync(this::loadChunk, AsyncChunkLoadUtil.queueTo(server))
                .exceptionally(throwable -> {
                    LOGGER.warn("Failed to load chunks for player {} ahead of login", this.playerName, throwable);
                    return null;
                });
    }

    public boolean isReady() {
        return this.future.isDone() || this.timing.elapsed(TimeUnit.SECONDS) >= TIMEOUT_SECONDS;
    }

    /**
     * Hands the chunk over to the player, whose own ticket takes a few ticks to arrive.
     */
    public void accept() {
        if (this.ticketWorld != null) {
            this.ticketWorld.getChunkManager().addTicket(ChunkTicketType.POST_TELEPORT, this.ticketPos, 33 - TICKET_LEVEL, (int) this.id);
        }
        this.release();
    }

    public void release() {
        this.released = true;
        if (this.ticketWorld != null) {
            ((IServerChunkManager) this.ticketWorld.getChunkManager()).getTicketManager()
                    .removeTicketWithLevel(LOGIN_CHUNK, this.ticketPos, TICKET_LEVEL, this.id);
            this.ticketWorld = null;
        }
    }

    // PlayerManager#loadPlayerData isn't used here because it would deserialize the data into the player twice
    private CompletableFuture<@Nullable NbtCompound> readPlayerData(GameProfile profile) {
        final NbtCompound hostData = this.server.isHost(profile) ? this.server.getSaveProperties().getPlayerData() : null;
        if (hostData != null) {
            return CompletableFuture.completedFuture(hostData);
        }
        final File file = this.server.getSavePath(WorldSavePath.PLAYERDATA).resolve(profile.getId() + ".dat").toFile();
        return CompletableFuture.supplyAsync(() -> {
            try {
                return file.isFile() ? NbtIo.readCompressed(file) : null;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, Util.getIoWorkerExecutor());
    }

    private CompletableFuture<Void> loadChunk(@Nullable NbtCompound playerData) {
        if (playerData == null) { // new players spawn in the spawn chunks
            return CompletableFuture.completedFuture(null);
        }

        final ServerWorld storedWorld = this.server.getWorld(
                DimensionType.worldFromDimensionNbt(new Dynamic<>(NbtOps.INSTANCE, playerData.get("Dimension")))
                        .result().orElse(World.OVERWORLD));
        final ServerWorld world = storedWorld != null ? storedWorld : this.server.getOverworld();
        final NbtList storedPos = playerData.getList("Pos", NbtElement.DOUBLE_TYPE);
        final ChunkPos pos = new ChunkPos(getChunkCoord(storedPos.getDouble(0)), getChunkCoord(storedPos.getDouble(2)));

        final AsyncSemaphore semaphore = AsyncChunkLoadUtil.getSemaphore(this.server);
        return semaphore.acquire().toCompletableFuture()
                .thenComposeAsync(unused -> this.addTicketAndLoad(world, pos), AsyncChunkLoadUtil.queueTo(this.server))
                .whenComplete((unused, throwable) -> semaphore.release());
    }

    private CompletableFuture<Void> addTicketAndLoad(ServerWorld world, ChunkPos pos) {
        if (this.released || this.server.isStopped()) {
            return CompletableFuture.completedFuture(null);
        }

        final ServerChunkManager chunkManager = world.getChunkManager();
        ((IServerChunkManager) chunkManager).getTicketManager().addTicketWithLevel(LOGIN_CHUNK, pos, TICKET_LEVEL, this.id);
        this.ticketWorld = world;
        this.ticketPos = pos;
        ((IServerChunkManager) chunkManager).invokeTick();
        final ChunkHolder chunkHolder = ((IThreadedAnvilChunkStorage) chunkManager.threadedAnvilChunkStorage).invokeGetCurrentChunkHolder(pos.toLong());
        if (chunkHolder == null) {
            throw new IllegalStateException("Chunk not there when requested");
        }
        return chunkHolder.getEntityTickingFuture().thenAccept(either -> {
            if (Config.SHOW_ASYNC_LOADING_MESSAGES && either.left().isPresent()) {
                LOGGER.info("Async chunk loading for player {} completed after {}", this.playerName, this.timing);
            }
        });
    }

    // [VanillaCopy] position limits from Entity#readNbt
    private static int getChunkCoord(double pos) {
        return ChunkSectionPos.getSectionCoord(MathHelper.clamp(pos, -3.0000512E7, 3.0000512E7));
    }

}
