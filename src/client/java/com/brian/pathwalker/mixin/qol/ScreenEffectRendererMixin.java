package com.brian.pathwalker.mixin.qol;

import com.brian.pathwalker.module.impl.qol.QolHooks;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.ScreenEffectRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** No Fire Overlay: the fire on screen drawn lower and fainter, or not at all. */
@Mixin(ScreenEffectRenderer.class)
public class ScreenEffectRendererMixin {
    @Inject(method = "submitFire", at = @At("HEAD"), cancellable = true)
    private static void pathwalker$hideFire(PoseStack poseStack, SubmitNodeCollector collector, TextureAtlasSprite sprite, CallbackInfo ci) {
        if (QolHooks.hideFire()) ci.cancel();
    }

    @ModifyConstant(method = "lambda$submitFire$0", constant = @Constant(floatValue = -0.3f))
    private static float pathwalker$fireHeight(float vanilla) {
        return QolHooks.fireHeight(vanilla);
    }

    @ModifyConstant(method = "buildFireQuad", constant = @Constant(intValue = -436207617))
    private static int pathwalker$fireColor(int vanilla) {
        return QolHooks.fireColor(vanilla);
    }
}
