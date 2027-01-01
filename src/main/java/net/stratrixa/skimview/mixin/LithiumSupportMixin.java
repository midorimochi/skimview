package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * As LithiumSweeperMixin, for the block an entity stands on.
 */
@Pseudo
@Mixin(targets = {"com.abdelaziz.canary.common.entity.CanaryEntityCollisions",
        "me.jellysquid.mods.lithium.common.entity.LithiumEntityCollisions"}, remap = false)
public abstract class LithiumSupportMixin {
    @WrapOperation(method = "getCollisionShapeBelowEntity", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;m_6522_(IILnet/minecraft/world/level/chunk/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;"))
    private static ChunkAccess skimview$supportChunk(Level level, int x, int z, ChunkStatus status, boolean load, Operation<ChunkAccess> original) {
        // first the stand-in: this call too waits for a chunk that is being generated
        ChunkAccess standIn = StandIns.collisionHookNeeded() ? StandIns.onLithiumCollision(level, x, z) : null;
        return standIn != null ? standIn : original.call(level, x, z, status, load);
    }
}
