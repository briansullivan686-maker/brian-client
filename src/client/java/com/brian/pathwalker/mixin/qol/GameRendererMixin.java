package com.brian.pathwalker.mixin.qol;

import com.brian.pathwalker.module.impl.qol.QolHooks;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Hide Hurt Shake: no camera jolt when hurt. */
@Mixin(GameRenderer.class)
public class GameRendererMixin {
    @Inject(method = "bobHurt", at = @At("HEAD"), cancellable = true)
    private void pathwalker$hurtShake(CameraRenderState camera, PoseStack poseStack, CallbackInfo ci) {
        if (QolHooks.hideHurtShake()) ci.cancel();
    }
}
