package net.stratrixa.skimview;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Leaves out the mixins that cannot work next to the installed mods, and hands the finished classes to {@link Features}. */
public final class SkimViewMixinPlugin implements IMixinConfigPlugin {
    /** The hooks into the vanilla chunk system (stand-in chunks and load radius). The others work with any chunk system. */
    private static final Set<String> CHUNK_SYSTEM = Set.of("DistanceManagerMixin", "FixedPlayerDistanceChunkTrackerMixin", "ServerChunkCacheMixin",
            "LevelMixin", "ChunkMapMixin", "BlockStateBaseMixin", "LevelTicksMixin", "LevelChunkMixin", "SableRapierPipelineMixin",
            "NeighborUpdatesMixin", "ShapeUpdateMixin", "LithiumSweeperMixin", "LithiumSupportMixin");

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
