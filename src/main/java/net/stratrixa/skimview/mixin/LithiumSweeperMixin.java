package net.stratrixa.skimview.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Lithium's block collisions do not use Level.getChunkForCollisions: they ask for the FULL chunk without loading it and
 * take a missing one for empty space (or wait for one that is loading). In a zone they get the stand-in, as vanilla's
 * collisions do (LevelMixin).
 */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.lithium.common.entity.movement.ChunkAwareBlockCollisionSweeper", remap = false)
public abstract class LithiumSweeperMixin {
    @WrapOperation(method = "nextSection", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;"))
    private ChunkAccess skimview$sweptChunk(Level level, int x, int z, ChunkStatus status, boolean load, Operation<ChunkAccess> original) {
        // first the stand-in: this call too waits for a chunk that is being generated
        ChunkAccess standIn = StandIns.collisionHookNeeded() ? StandIns.onLithiumCollision(level, x, z) : null;
        return standIn != null ? standIn : original.call(level, x, z, status, load);
    }
}
