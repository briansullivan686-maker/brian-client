package com.pathwalker.movement;

import com.mojang.blaze3d.platform.InputConstants;
import com.pathwalker.PathWalkerClient;
import com.pathwalker.mining.MiningEngine;
import com.pathwalker.mining.WalkBreakEngine;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;

/**
 * Hands off while anything runs (PathWalkerConfig.lockInput): a trip (walking or teleporting), a miner, Farming. Your
 * mouse is let go, so the cursor is free and moving it does not turn the view, and your clicks, scroll and the keys that
 * move you, click, jump, sneak, sprint, drop or change the held item are ignored. Everything else still works: the Stop
 * key, each module's own key, chat, Escape, the menu.
 *
 * The game itself is kept believing it has the mouse (MouseHandler.mouseGrabbed): it holds a left click only while it
 * does, and the miners hold theirs. Only the cursor is shown and what you do with the mouse is dropped
 * (mixin MouseLockMixin); the keys are dropped where the game sets them from your keyboard (KeyLockMixin).
 */
public final class InputLock {
	private static boolean locked;

	private InputLock() {
	}

	/** Whether your mouse and the game's movement keys are taken from you now. */
	public static boolean locked() {
		return locked;
	}

	/** Whether anything is running that the lock is for. */
	public static boolean running() {
		var navigation = PathWalkerClient.navigation();
		if (navigation != null && navigation.isActive()) {
			return true;
		}
		var aotv = PathWalkerClient.aotv();
		if (aotv != null && aotv.isActive()) {
			return true;
		}
		for (MiningEngine miner : PathWalkerClient.miners()) {
			if (miner.isMining()) {
				return true;
			}
		}
		for (WalkBreakEngine miner : PathWalkerClient.walkMiners()) {
			if (miner.isMining()) {
				return true;
			}
		}
		var forager = PathWalkerClient.forager();
		if (forager != null && forager.isMining()) {
			return true;
		}
		var farmer = PathWalkerClient.farmer();
		return farmer != null && farmer.isMining();
	}

	/** Once a game tick: locks when something starts, gives everything back when it stops. */
	public static void tick(Minecraft minecraft) {
		var navigation = PathWalkerClient.navigation();
		boolean want = navigation != null && navigation.config().lockInput && minecraft.player != null && running();
		if (want && !locked) {
			locked = true;
			freeCursor(minecraft);
			PathWalkerClient.LOGGER.info("[lock] mouse and keys locked while running");
		}
		if (locked && minecraft.gui.screen() == null && !minecraft.mouseHandler.isMouseGrabbed()) {
			// The game takes the mouse only while its window is in front, and a held click digs only while it has it: a
			// macro started (or a test window opened) behind another window held the click and mined nothing. Locked, the
			// game is told it has the mouse; the cursor stays free.
			((com.pathwalker.movement.mixin.MouseGrabAccessor) minecraft.mouseHandler).pathwalker$setMouseGrabbed(true);
			PathWalkerClient.LOGGER.info("[lock] the game did not have the mouse (window not in front): told it has");
		}
		if (!want && locked) {
			locked = false;
			PathWalkerClient.LOGGER.info("[lock] mouse and keys given back");
			if (minecraft.gui.screen() == null && minecraft.mouseHandler.isMouseGrabbed()) {
				// Take the mouse back as the game does after a menu: centred, and the jump from where the cursor was ignored.
				minecraft.mouseHandler.releaseMouse();
				minecraft.mouseHandler.grabMouse();
			}
			// Keys you pressed or let go of while locked: as they are now on the keyboard.
			KeyMapping.setAll();
		}
	}

	/** The cursor shown and free, while the game goes on as if it had the mouse. */
	public static void freeCursor(Minecraft minecraft) {
		if (locked && minecraft.gui.screen() == null && minecraft.mouseHandler.isMouseGrabbed()) {
			var window = minecraft.getWindow();
			InputConstants.releaseMouse(window, window.getScreenWidth() / 2.0, window.getScreenHeight() / 2.0);
		}
	}

	/** Whether what you do with the mouse is dropped: locked, and no menu open (a menu still gets your clicks). */
	public static boolean dropMouse() {
		return locked && Minecraft.getInstance().gui.screen() == null;
	}

	/** Whether a key from your keyboard is dropped: one bound to moving, clicking, jumping, sneaking, sprinting, dropping or the hotbar. */
	public static boolean dropKey(InputConstants.Key key) {
		if (!locked || key == null) {
			return false;
		}
		Options o = Minecraft.getInstance().options;
		KeyMapping[] taken = {o.keyUp, o.keyDown, o.keyLeft, o.keyRight, o.keyJump, o.keyShift, o.keySprint, o.keyAttack, o.keyUse,
			o.keyPickItem, o.keyDrop, o.keySwapOffhand};
		for (KeyMapping mapping : taken) {
			if (mapping.matches(key)) {
				return true;
			}
		}
		for (KeyMapping mapping : o.keyHotbarSlots) {
			if (mapping.matches(key)) {
				return true;
			}
		}
		return false;
	}
}
