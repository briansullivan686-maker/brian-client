package com.brian.pathwalker.mixin.qol;

import com.brian.pathwalker.module.impl.qol.QolHooks;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Zoom: the scroll wheel zooms while zoomed, and the mouse turns slower the further in. */
@Mixin(MouseHandler.class)
public class MouseHandlerMixin {
    @Shadow @Final private Minecraft minecraft;
    @Shadow private double accumulatedDX;
    @Shadow private double accumulatedDY;

    @Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
    private void pathwalker$zoomScroll(long handle, double xOffset, double yOffset, CallbackInfo ci) {
        if (handle == minecraft.getWindow().handle() && QolHooks.scrolled(yOffset)) ci.cancel();
    }

    @Inject(method = "turnPlayer", at = @At("HEAD"))
    private void pathwalker$zoomMouse(double movementTime, CallbackInfo ci) {
        double scale = QolHooks.mouseScale();
        if (scale < 0.999) {
            accumulatedDX *= scale;
            accumulatedDY *= scale;
        }
    }
}
