package com.pathwalker.movement.mixin;

import com.pathwalker.movement.InputLock;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** InputLock: while something runs, your mouse moves, clicks and scrolls are dropped, and the cursor stays free. */
@Mixin(MouseHandler.class)
public class MouseLockMixin {
	@Shadow @Final private Minecraft minecraft;

	@Inject(method = "onMove", at = @At("HEAD"), cancellable = true)
	private void pathwalker$lockMove(long handle, double x, double y, double dx, double dy, CallbackInfo ci) {
		if (InputLock.dropMouse()) {
			ci.cancel();
		}
	}

	@Inject(method = "onButton", at = @At("HEAD"), cancellable = true)
	private void pathwalker$lockButton(long handle, MouseButtonInfo info, int action, CallbackInfo ci) {
		if (InputLock.dropMouse()) {
			ci.cancel();
		}
	}

	@Inject(method = "onScroll", at = @At("HEAD"), cancellable = true)
	private void pathwalker$lockScroll(long handle, double x, double y, CallbackInfo ci) {
		if (InputLock.dropMouse()) {
			ci.cancel();
		}
	}

	/** A menu closed while locked: the game takes the mouse again; the cursor is let go again. */
	@Inject(method = "grabMouse", at = @At("TAIL"))
	private void pathwalker$lockGrab(CallbackInfo ci) {
		InputLock.freeCursor(minecraft);
	}
}
