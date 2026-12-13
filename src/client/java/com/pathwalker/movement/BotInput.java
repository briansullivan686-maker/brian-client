package com.pathwalker.movement;

import net.minecraft.client.player.ClientInput;
import net.minecraft.world.entity.player.Input;

/** Stands in for the keyboard. The game handles these keys exactly as if a person pressed them. */
public final class BotInput extends ClientInput {
	private Controls controls = Controls.idle(0.0F);

	/** Ticks on which forward-only had to take a side or back key off (some driver other than the planners chose one). */
	public static int stripped;

	/** Ticks on which forward-only let a side or back key through, because nothing had moved the player for a second. */
	public static int letThrough;
	private int strippedInARow;

	public void set(Controls controls) {
		if (MovementOptimizer.forwardOnly && (controls.left() || controls.right() || controls.back())) {
			if (++strippedInARow > STUCK_TICKS) {
				// A second of keys taken off and nothing else moving: wedged by a cactus, the step back is let through
				// rather than standing there for good (s47: 90 s against one).
				letThrough++;
			} else {
				stripped++;
				// Nothing held rather than W alone: W would go 45 degrees off the way the driver meant, perhaps into what it steered round.
				controls = new Controls(controls.yaw(), false, false, false, false, false, false);
			}
		} else {
			strippedInARow = 0;
		}
		this.controls = controls;
	}

	private static final int STUCK_TICKS = 20;

	@Override
	public void tick() {
		keyPresses = new Input(controls.forward(), controls.back(), controls.left(), controls.right(), controls.jump(), false, controls.sprint());
		moveVector = PhysicsSimulator.rawInput(controls);
	}
}
