package com.ishland.vmp.mixins.chunk.loading.async_chunk_on_player_login;

import com.ishland.vmp.common.chunk.loading.async_chunks_on_player_login.LoginChunkPreload;
import com.mojang.authlib.GameProfile;
import net.minecraft.network.ClientConnection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerManager;
import net.minecraft.server.network.ServerLoginNetworkHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLoginNetworkHandler.class)
public abstract class MixinServerLoginNetworkHandler {

    @Unique
    private static final int VMP_MAX_WAITING_LOGIN_TICKS = 500; // vanilla kicks at 600

    @Shadow @Final MinecraftServer server;

    @Shadow @Final public ClientConnection connection;

    @Shadow GameProfile profile;

    @Shadow private int loginTicks;

    @Shadow protected abstract GameProfile toOfflineProfile(GameProfile profile);

    @Unique
    private LoginChunkPreload vmp$chunkPreload;

    @Inject(method = "acceptPlayer", at = @At("HEAD"), cancellable = true)
    private void waitForChunks(CallbackInfo ci) {
        if (this.vmp$chunkPreload == null) {
            final GameProfile profile = this.profile.isComplete() ? this.profile : this.toOfflineProfile(this.profile);
            final PlayerManager playerManager = this.server.getPlayerManager();
            if (playerManager.getPlayer(profile.getId()) != null || playerManager.checkCanJoin(this.connection.getAddress(), profile) != null) {
                return; // the chunk is already loaded, or the player is about to be rejected
            }
            this.vmp$chunkPreload = new LoginChunkPreload(this.server, profile);
        }
        if (!this.vmp$chunkPreload.isReady() && this.loginTicks < VMP_MAX_WAITING_LOGIN_TICKS) {
            ci.cancel();
        }
    }

    @Inject(method = "acceptPlayer", at = @At("RETURN"))
    private void afterAcceptPlayer(CallbackInfo ci) {
        if (this.vmp$chunkPreload != null) {
            this.vmp$chunkPreload.accept();
        }
    }

    @Inject(method = "onDisconnected", at = @At("RETURN"))
    private void afterDisconnected(CallbackInfo ci) {
        if (this.vmp$chunkPreload != null) {
            this.vmp$chunkPreload.release();
        }
    }

}
