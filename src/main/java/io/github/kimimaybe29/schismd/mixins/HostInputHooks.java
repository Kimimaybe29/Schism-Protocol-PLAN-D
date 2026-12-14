package io.github.kimimaybe29.schismd.mixins;

import io.github.kimimaybe29.schismd.Control;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.ClientInput;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class HostInputHooks {
    @Inject(method = "handleKeybinds", at = @At("HEAD"), cancellable = true)
    private void schismWorkerBindings(CallbackInfo ci) {
        if (Control.active()) {
            Control.bindings((Minecraft) (Object) this);
            ci.cancel();
        }
    }
}

@Mixin(KeyboardInput.class)
abstract class HostMovementHooks extends ClientInput {
    @Inject(method = "tick", at = @At("RETURN"))
    private void schismNeutralHostMovement(CallbackInfo ci) {
        if (Control.active()) {
            keyPresses = Input.EMPTY;
            moveVector = Vec2.ZERO;
        }
    }
}
