package com.ishland.vmp.mixins.networking.eventloops;

import com.ishland.vmp.common.networking.eventloops.VMPEventLoops;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.NetworkSide;
import net.minecraft.network.NetworkState;
import net.minecraft.network.Packet;
import net.minecraft.network.PacketCallbacks;
import net.minecraft.network.listener.TickablePacketListener;
import net.minecraft.server.network.ServerLoginNetworkHandler;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.ArrayDeque;
import java.util.Queue;

@Mixin(ClientConnection.class)
public abstract class MixinClientConnection {

    @Shadow private Channel channel;

    @Shadow @Final private NetworkSide side;

    @Shadow protected abstract void sendImmediately(Packet<?> packet, @Nullable PacketCallbacks callbacks);

    @Unique
    private final Object vmp$reregistrationLock = new Object();

    @Unique
    private boolean isReregistering = false;

    @Unique
    private EventLoopGroup currentGroup = null;

    @Unique
    private EventLoopGroup pendingReregistration = null;

    @Unique
    private boolean vmp$inPlayState = false;

    // PLAY is the last state of a connection, so once it has arrived in the event loop for it, there are no more
    // switches to wait for and packets can skip the lock. Only written while holding the lock.
    @Unique
    private volatile boolean vmp$settled = false;

    // Tasks submitted to the old and the new event loop have no defined order between them,
    // so everything that comes from other threads during the switch has to wait for its end.
    @Unique
    private final Queue<Runnable> vmp$heldTasks = new ArrayDeque<>();

    @Redirect(method = "setState", at = @At(value = "INVOKE", target = "Lio/netty/channel/ChannelConfig;setAutoRead(Z)Lio/netty/channel/ChannelConfig;"))
    private ChannelConfig onSetState(ChannelConfig instance, boolean b, NetworkState state) {
        // only servers need to defend against DoS attacks
        final EventLoopGroup group = this.side == NetworkSide.SERVERBOUND && this.channel.config() == instance
                ? VMPEventLoops.getEventLoopGroup(this.channel, state) : null;
        synchronized (this.vmp$reregistrationLock) {
            this.vmp$inPlayState = state == NetworkState.PLAY;
            if (group != null) reregister(group);
            this.vmp$updateSettled();
        }
        return group != null ? instance : instance.setAutoRead(b); // may handle packets, don't hold the lock
    }

    @Unique
    private void vmp$updateSettled() {
        this.vmp$settled = this.vmp$inPlayState && !this.isReregistering;
    }

    @Redirect(method = {"send(Lnet/minecraft/network/Packet;Lnet/minecraft/network/PacketCallbacks;)V", "sendQueuedPackets"}, at = @At(value = "INVOKE", target = "Lnet/minecraft/network/ClientConnection;sendImmediately(Lnet/minecraft/network/Packet;Lnet/minecraft/network/PacketCallbacks;)V"), require = 2)
    private void sendInOrder(ClientConnection instance, Packet<?> packet, @Nullable PacketCallbacks callbacks) {
        if (this.vmp$settled) {
            this.sendImmediately(packet, callbacks);
            return;
        }
        synchronized (this.vmp$reregistrationLock) {
            if (!this.channel.eventLoop().inEventLoop() || !this.channel.isRegistered()) {
                if (this.isReregistering) {
                    this.vmp$heldTasks.add(() -> this.sendImmediately(packet, callbacks));
                } else {
                    this.sendImmediately(packet, callbacks);
                }
                return;
            }
        }
        this.sendImmediately(packet, callbacks); // runs packet callbacks, don't hold the lock
    }

    @Redirect(method = "disconnect", at = @At(value = "INVOKE", target = "Lio/netty/channel/Channel;close()Lio/netty/channel/ChannelFuture;", remap = false))
    private ChannelFuture closeInOrder(Channel instance) {
        synchronized (this.vmp$reregistrationLock) {
            if (!instance.eventLoop().inEventLoop()) {
                if (!this.isReregistering) return instance.close();
                final ChannelPromise promise = instance.newPromise();
                this.vmp$heldTasks.add(() -> instance.close(promise));
                return promise;
            }
        }
        return instance.close();
    }

    // Fabric API tracks its login queries when they are really sent, and would accept the player
    // without waiting for the answers if they are still being held.
    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/network/listener/TickablePacketListener;tick()V"))
    private void delayLoginTick(TickablePacketListener instance) {
        if (instance instanceof ServerLoginNetworkHandler) {
            synchronized (this.vmp$reregistrationLock) {
                if (this.isReregistering) return;
            }
        }
        instance.tick();
    }

    @Unique
    private void reregister(EventLoopGroup group) {
        synchronized (this.vmp$reregistrationLock) {
            if (isReregistering) {
                pendingReregistration = group;
                return;
            }
            if (group == currentGroup) {
                this.channel.config().setAutoRead(true);
                return;
            }

            ChannelPromise promise = this.channel.newPromise();
            this.channel.config().setAutoRead(false);
            isReregistering = true;
            currentGroup = group;
            this.vmp$updateSettled();
//            System.out.println("Deregistering " + this.channel);
            this.channel.deregister().addListener(future -> {
                if (future.isSuccess()) {
//                    System.out.println("Reregistering " + this.channel);
                    group.register(promise);
                } else {
                    promise.setFailure(new RuntimeException("Failed to deregister channel", future.cause()));
                }
            });
            promise.addListener(future -> {
                if (!future.isSuccess()) {
                    this.channel.pipeline().fireExceptionCaught(future.cause());
                }
                synchronized (this.vmp$reregistrationLock) {
                    isReregistering = false;
                    if (future.isSuccess()) {
//                        System.out.println("Reregistered " + this.channel);
                        this.channel.config().setAutoRead(true);
                    }
                    if (pendingReregistration != null) {
                        final EventLoopGroup pending = pendingReregistration;
                        pendingReregistration = null;
                        reregister(pending);
                    }
                    if (!isReregistering) {
                        Runnable task;
                        while ((task = this.vmp$heldTasks.poll()) != null) {
                            this.channel.eventLoop().execute(task);
                        }
                    }
                    this.vmp$updateSettled(); // after the held tasks, so that nothing overtakes them
                }
            });
        }
    }

}
