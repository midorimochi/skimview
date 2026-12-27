package net.stratrixa.skimview.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.stratrixa.skimview.standin.StandIns;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A tick scheduled in a chunk that is only a stand-in (vanilla drops it) is kept and scheduled when the chunk loads. */
@Mixin(LevelTicks.class)
public abstract class LevelTicksMixin<T> {
    @Shadow
    @Final
    private Long2ObjectMap<LevelChunkTicks<T>> allContainers;

    @Inject(method = "schedule", at = @At("HEAD"), cancellable = true)
    private void skimview$deferTick(ScheduledTick<T> tick, CallbackInfo ci) {
        if (StandIns.hookNeeded() && !this.allContainers.containsKey(ChunkPos.asLong(tick.pos()))
                && StandIns.deferTick((LevelTicks<?>) (Object) this, tick)) {
            ci.cancel();
        }
    }
}
