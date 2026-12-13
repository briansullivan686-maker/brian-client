package com.brian.pathwalker.mixin.qol;

import com.brian.pathwalker.module.impl.qol.QolHooks;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Zoom: narrows the field of view. */
@Mixin(Camera.class)
public class CameraMixin {
    @Inject(method = "calculateFov", at = @At("RETURN"), cancellable = true)
    private void pathwalker$zoom(float partialTick, CallbackInfoReturnable<Float> cir) {
        float zoom = QolHooks.zoom();
        if (zoom > 1.001f) cir.setReturnValue(cir.getReturnValueF() / zoom);
    }
}
