package io.github.kimimaybe29.schismd.mixins;

import io.github.kimimaybe29.schismd.Control;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(KeyboardHandler.class)
abstract class InputHooks {
    @Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
    private void schismKeys(long window, int action, KeyEvent event, CallbackInfo ci) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getWindow().handle() == window && Control.key(mc, action, event)) ci.cancel();
    }
}
