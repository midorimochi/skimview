package net.stratrixa.skimview;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Leaves out the mixins that cannot work next to the installed mods, and hands the finished classes to {@link Features}. */
public final class SkimViewMixinPlugin implements IMixinConfigPlugin {
    /**
     * Left out where another mod replaces the chunk system: the load radius (which chunks load is that mod's business) and
     * the fixes of vanilla's unload tasks (there are none then). The stand-in hooks only need what such a mod keeps: getChunk
     * waits at the same place, a holder tells whether its chunk is FULL, and status changes and chunk events are sent.
     */
    private static final Set<String> CHUNK_SYSTEM = Set.of("DistanceManagerMixin", "FixedPlayerDistanceChunkTrackerMixin", "ChunkMapUnloadMixin");

    @Override
    public void onLoad(String mixinPackage) {}

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        String name = mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1);
        if (CHUNK_SYSTEM.contains(name) && Features.chunkSystemMod() != null) {
            return false;
        }
        if (name.startsWith("Lithium")) {
            return Features.modLoaded("lithium");
        }
        if (name.startsWith("Turbo")) {
            return Features.modLoaded("dhturbo");
        }
        if (name.startsWith("Sable")) {
            return Features.modLoaded("sable");
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        // The same node goes on to the other mods' mixins and is then written, so it shows the final code later.
        Features.record(targetClassName.replace('/', '.'), targetClass);
    }
}
