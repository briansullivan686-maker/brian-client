package com.voidclient.gui.mixin;

import com.voidclient.gui.lab.GuiLabClient;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Headless GUI Lab runs (tools/guilab-test.ps1) never take the mouse: every menu opened or closed made the test game
 * grab and release it, which moved the cursor of whoever was using the computer (the user, 2026-12-13: "the test keep
 * reseting my mouse possiton"). The game is told it has or has not the mouse; the cursor is never touched.
 */
@Mixin(MouseHandler.class)
public abstract class LabMouseMixin {
	@Shadow
	private boolean mouseGrabbed;

	@Inject(method = "grabMouse", at = @At("HEAD"), cancellable = true)
	private void voidgui$noGrab(CallbackInfo ci) {
		if (GuiLabClient.headless()) {
			mouseGrabbed = true;
			ci.cancel();
		}
	}

	@Inject(method = "releaseMouse", at = @At("HEAD"), cancellable = true)
	private void voidgui$noRelease(CallbackInfo ci) {
		if (GuiLabClient.headless()) {
			mouseGrabbed = false;
			ci.cancel();
		}
	}
}
