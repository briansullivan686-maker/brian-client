package com.brian.pathwalker.mixin.qol;

import com.brian.pathwalker.module.impl.qol.QolHooks;
import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Fullbright: lights the world the way night vision does. */
@Mixin(LightmapRenderStateExtractor.class)
public class LightmapMixin {
    @Inject(method = "extract", at = @At("TAIL"))
    private void pathwalker$fullbright(LightmapRenderState state, float partialTick, CallbackInfo ci) {
        float strength = QolHooks.fullbright();
        if (strength > 0f && strength > state.nightVisionEffectIntensity) {
            state.nightVisionEffectIntensity = strength;
            state.needsUpdate = true;
        }
    }
}
