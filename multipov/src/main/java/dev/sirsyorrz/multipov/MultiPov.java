package dev.sirsyorrz.multipov;

import com.moulberry.flashback.action.ActionRegistry;
import com.moulberry.flashback.playback.ReplayServer;
import net.fabricmc.api.ModInitializer;

import java.util.Map;

public class MultiPov implements ModInitializer {
    public static final String MOD_ID = "multipov";

    @Override
    public void onInitialize() {
        ActionRegistry.register(ActionSetLevel.INSTANCE);
    }

    /** Merged replays list this mod in their metadata; everything else plays exactly as stock Flashback. */
    public static boolean isMerged(ReplayServer server) {
        Map<String, String> mods = server.getMetadata().modVersions;
        return mods != null && mods.containsKey(MOD_ID);
    }
}
