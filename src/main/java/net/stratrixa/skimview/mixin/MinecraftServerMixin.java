package net.stratrixa.skimview.mixin;

import net.minecraft.server.MinecraftServer;
import net.stratrixa.skimview.SkimView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {
    /**
     * Also reached after a crash or a failed start, when ServerStoppingEvent is not sent: the worlds are saved right after
     * this, and in singleplayer the next world may start in the same game.
     */
    @Inject(method = "stopServer", at = @At("HEAD"))
    private void skimview$stop(CallbackInfo ci) {
        SkimView.stop((MinecraftServer) (Object) this);
    }
}
