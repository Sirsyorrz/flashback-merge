package dev.sirsyorrz.multipov.mixin;

import com.moulberry.flashback.playback.ReplayGamePacketHandler;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ReplayGamePacketHandler.class, remap = false)
public interface ReplayGamePacketHandlerAccessor {
    @Accessor("currentDimension")
    void multipov$setCurrentDimension(ResourceKey<Level> dimension);
}
