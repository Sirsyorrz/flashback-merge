package dev.sirsyorrz.multipov.mixin;

import com.moulberry.flashback.playback.ReplayConfigurationPacketHandler;
import com.moulberry.flashback.playback.ReplayGamePacketHandler;
import com.moulberry.flashback.playback.ReplayServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ReplayServer.class, remap = false)
public interface ReplayServerAccessor {
    @Accessor("gamePacketHandler")
    ReplayGamePacketHandler multipov$getGamePacketHandler();

    @Accessor("configurationPacketHandler")
    ReplayConfigurationPacketHandler multipov$getConfigurationPacketHandler();
}
