package dev.sirsyorrz.multipov;

import com.moulberry.flashback.action.Action;
import com.moulberry.flashback.ext.ServerLevelExt;
import com.moulberry.flashback.playback.EmptyLevelSource;
import com.moulberry.flashback.playback.ReplayServer;
import dev.sirsyorrz.multipov.mixin.ReplayGamePacketHandlerAccessor;
import dev.sirsyorrz.multipov.mixin.ReplayServerAccessor;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.CommonPlayerSpawnInfo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.DerivedLevelData;
import net.minecraft.world.level.storage.ServerLevelData;

import java.util.List;

/**
 * Routes the following replay packets into another dimension without tearing down the current one,
 * unlike a respawn packet, which makes Flashback discard the old level and move the camera.
 */
public final class ActionSetLevel implements Action {
    public static final ActionSetLevel INSTANCE = new ActionSetLevel();
    private static final Identifier NAME = Identifier.fromNamespaceAndPath(MultiPov.MOD_ID, "action/set_level");

    private ActionSetLevel() {}

    @Override
    public Identifier name() {
        return NAME;
    }

    @Override
    public void handle(ReplayServer server, RegistryFriendlyByteBuf buf) {
        CommonPlayerSpawnInfo info = CommonPlayerSpawnInfo.STREAM_CODEC.decode(buf);
        ReplayServerAccessor accessor = (ReplayServerAccessor) server;
        accessor.multipov$getConfigurationPacketHandler().flushPendingConfiguration();
        // Pending entities are added to whatever level is current when flushed.
        accessor.multipov$getGamePacketHandler().flushPendingEntities();

        ResourceKey<Level> dimension = info.dimension();
        if (server.getLevel(dimension) == null) createLevel(server, info);
        ((ReplayGamePacketHandlerAccessor) accessor.multipov$getGamePacketHandler()).multipov$setCurrentDimension(dimension);
    }

    // Mirrors ReplayGamePacketHandler.ensureWorldCreated, minus deleting the previous level and moving viewers.
    private static void createLevel(ReplayServer server, CommonPlayerSpawnInfo info) {
        ResourceKey<Level> dimension = info.dimension();
        ServerLevelData levelData = server.worldData.overworldData();
        if (dimension != Level.OVERWORLD) levelData = new DerivedLevelData(server.worldData, levelData);
        Holder.Reference<Biome> plains = server.registryAccess().lookupOrThrow(Registries.BIOME).get(Biomes.PLAINS).orElseThrow();
        LevelStem stem = new LevelStem(info.dimensionType(), new EmptyLevelSource(plains));
        ServerLevel level = new ServerLevel(server, server.executor, server.storageSource, levelData, dimension, stem,
                false, info.seed(), List.of(), false);
        level.noSave = true;
        ServerLevelEvents.LOAD.invoker().onLevelLoad(server, level);
        server.levels.put(dimension, level);
        server.getPlayerList().addWorldborderListener(level);
        ((ServerLevelExt) level).flashback$setCanSpawnEntities(false);
        ((ServerLevelExt) level).flashback$setSeedHash(info.seed());
    }
}
