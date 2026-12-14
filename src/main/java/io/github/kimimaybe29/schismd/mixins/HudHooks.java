package io.github.kimimaybe29.schismd.mixins;

import io.github.kimimaybe29.schismd.Control;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Hud.class)
abstract class HudHooks {
    @Inject(method = "extractHotbarAndDecorations", at = @At("HEAD"), cancellable = true)
    private void schismWorkerHud(GuiGraphicsExtractor extract, DeltaTracker ticks, CallbackInfo ci) {
        if (Control.active()) {
            Control.renderHud(extract);
            ci.cancel();
        } else Control.markHostHud();
    }

    @Inject(method = {"extractCameraOverlays", "extractEffects"}, at = @At("HEAD"), cancellable = true)
    private void schismSuppressHostStatus(GuiGraphicsExtractor extract, DeltaTracker ticks, CallbackInfo ci) {
        if (Control.active()) ci.cancel();
    }
}

@Mixin(GameRenderer.class)
abstract class ViewHooks {
    @Inject(method = "renderItemInHand", at = @At("HEAD"), cancellable = true)
    private void schismNoHostHand(CallbackInfo ci) { if (Control.active()) ci.cancel(); }

    @Inject(method = "shouldRenderBlockOutline", at = @At("HEAD"), cancellable = true)
    private void schismNoHostOutline(CallbackInfoReturnable<Boolean> cir) {
        if (Control.active()) cir.setReturnValue(false);
    }
}
