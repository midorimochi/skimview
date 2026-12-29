package net.stratrixa.skimview;

import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;

/** In which dimensions the mod works. */
public final class Dimensions {
    private Dimensions() {}

    /**
     * Every dimension with a noise-based generator, and those of extraDimensions; never those of excludedDimensions. Asked
     * for each scan and each physics read, so it is only a type check while both lists are empty.
     */
    public static boolean handled(ServerLevel level) {
        List<? extends String> excluded = Config.EXCLUDED_DIMENSIONS.get();
        List<? extends String> extra = Config.EXTRA_DIMENSIONS.get();
        if (!excluded.isEmpty() || !extra.isEmpty()) {
            String id = level.dimension().location().toString();
            if (excluded.contains(id)) {
                return false;
            }
            if (extra.contains(id)) {
                return true;
            }
        }
        return level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator;
    }
}
