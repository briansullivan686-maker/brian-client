/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.mixin.event.render;

import com.brian.pathwalker.event.impl.GuiEvent;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// The GUI template builds for 26.1 to 26.4 with Stonecutter; Brian Client is 26.3 only, so this is its 26.3 form
// (from 26.2 the class is Hud, and until 26.4 the methods still take a DeltaTracker).
@Mixin(net.minecraft.client.gui.Hud.class)
public abstract class GuiMixin {
    @Inject(method = "extractRenderState", at = @At("HEAD"))
    private void pathwalker$render$pre(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        new GuiEvent.Render.Any.Pre(graphics).post();
    }

    @Inject(
            method = "extractRenderState",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/Hud;extractSleepOverlay(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V"
            )
    )
    private void pathwalker$render$main(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        new GuiEvent.Render.Any.Main(graphics).post();
    }

    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void pathwalker$render$post(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
        new GuiEvent.Render.Any.Post(graphics).post();
    }
}
