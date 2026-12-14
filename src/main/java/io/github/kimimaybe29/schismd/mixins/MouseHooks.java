package io.github.kimimaybe29.schismd.mixins;

import io.github.kimimaybe29.schismd.Control;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
abstract class MouseHooks {
    @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    private void schismWorkerScroll(long window, double horizontal, double vertical, CallbackInfo ci) {
        if (net.minecraft.client.Minecraft.getInstance().getWindow().handle() == window && Control.scroll(vertical)) ci.cancel();
    }

    @Redirect(method = "turnPlayer", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/player/LocalPlayer;turn(DD)V"))
    private void schismWorkerLook(LocalPlayer host, double x, double y) {
        if (Control.active()) Control.turn(x, y);
        else host.turn(x, y);
    }
}
