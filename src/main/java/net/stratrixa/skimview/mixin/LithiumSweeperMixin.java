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
 * The block collisions of Lithium (on Forge 1.20.1 its ports Canary and Radium) ask for the FULL chunk without loading it and
 * take a missing one for empty space (or wait for one that is loading). In a zone they get the stand-in, as vanilla's
 * collisions do (LevelMixin). The names of Minecraft's members are written as they are in the game (SRG): the target is
 * another mod's class. m_6522_ = Level.getChunk.
 */
@Pseudo
@Mixin(targets = {"com.abdelaziz.canary.common.entity.movement.ChunkAwareBlockCollisionSweeper",
        "me.jellysquid.mods.lithium.common.entity.movement.ChunkAwareBlockCollisionSweeper"}, remap = false)
public abstract class LithiumSweeperMixin {
    @WrapOperation(method = "nextSection", require = 0, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;m_6522_(IILnet/minecraft/world/level/chunk/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;"))
    private ChunkAccess skimview$sweptChunk(Level level, int x, int z, ChunkStatus status, boolean load, Operation<ChunkAccess> original) {
        // first the stand-in: this call too waits for a chunk that is being generated
        ChunkAccess standIn = StandIns.collisionHookNeeded() ? StandIns.onLithiumCollision(level, x, z) : null;
        return standIn != null ? standIn : original.call(level, x, z, status, load);
    }
}
