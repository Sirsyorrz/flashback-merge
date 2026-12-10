package dev.sirsyorrz.multipov.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.moulberry.flashback.io.ReplayReader;
import com.moulberry.flashback.playback.ReplayPlayer;
import com.moulberry.flashback.playback.ReplayServer;
import dev.sirsyorrz.multipov.MultiPov;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;

@Mixin(value = ReplayServer.class, remap = false)
public abstract class ReplayServerMixin {

    // A snapshot only rebuilds the levels it mentions, so stale entities in the other dimensions must go first.
    @Inject(method = "playSnapshot", at = @At("HEAD"))
    private void multipov$clearAllLevels(ReplayReader reader, CallbackInfo ci) {
        ReplayServer server = (ReplayServer) (Object) this;
        if (!MultiPov.isMerged(server)) return;
        for (ServerLevel level : new ArrayList<>(server.levels.values())) server.clearLevel(level);
        ((ReplayGamePacketHandlerAccessor) ((ReplayServerAccessor) server).multipov$getGamePacketHandler())
                .multipov$setCurrentDimension(Level.OVERWORLD);
    }

    // Keep spectating a player after they go through a portal, since their new entity lives in another level.
    @WrapOperation(method = "tickServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;getEntity(Ljava/util/UUID;)Lnet/minecraft/world/entity/Entity;"))
    private Entity multipov$findSpectatedAnywhere(ServerLevel level, UUID uuid, Operation<Entity> original) {
        Entity entity = original.call(level, uuid);
        if (entity != null || !MultiPov.isMerged((ReplayServer) (Object) this)) return entity;
        for (ServerLevel other : ((ReplayServer) (Object) this).getAllLevels()) {
            if (other == level) continue;
            Entity found = other.getEntity(uuid);
            if (found != null && !found.isRemoved()) return found;
        }
        return null;
    }

    // Merged replays have no local player, so start the camera on the first recorded player instead.
    @Inject(method = "tryFollowLocalPlayer", at = @At("HEAD"), cancellable = true)
    private void multipov$followAnyPlayer(CallbackInfo ci) {
        ReplayServer server = (ReplayServer) (Object) this;
        if (!MultiPov.isMerged(server)) return;
        ci.cancel();
        server.followLocalPlayerNextTickIfWrongDimension = false;
        for (ReplayPlayer viewer : server.getReplayViewers()) {
            if (!viewer.followLocalPlayerNextTick) continue;
            ServerPlayer target = null;
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player instanceof ReplayPlayer || player.isRemoved()) continue;
                if (target == null || player.level() == viewer.level() && target.level() != viewer.level()) target = player;
            }
            if (target == null) continue;
            viewer.followLocalPlayerNextTick = false;
            viewer.teleportTo((ServerLevel) target.level(), target.getX(), target.getY(), target.getZ(), Set.of(),
                    target.getYRot(), target.getXRot(), false);
        }
    }
}
