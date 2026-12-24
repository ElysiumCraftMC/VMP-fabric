package com.ishland.vmp.mixins.chunk.c2me_entity_flush_compat;

import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.storage.EntityChunkDataAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EntityChunkDataAccess.class)
public class MixinEntityChunkDataAccess {

    @Shadow @Final private ServerWorld world;

    // C2ME finishes loading entities on the chunk manager's executor instead of the one awaitAll runs. Without this,
    // ServerEntityManager#flush waits forever for entities that are still being loaded when the server stops.
    @Inject(method = "awaitAll", at = @At("RETURN"))
    private void runTasksMovedByC2ME(boolean sync, CallbackInfo ci) {
        if (!this.world.getServer().isOnThread()) return;
        //noinspection StatementWithEmptyBody
        while (this.world.getChunkManager().executeQueuedTasks()) {
        }
    }

}
