package com.pathwalker.movement;

/** One tick of ordinary player input: where to look and which movement keys are held. */
public record Controls(float yaw, boolean forward, boolean back, boolean left, boolean right, boolean jump, boolean sprint) {
	public static Controls idle(float yaw) {
		return new Controls(yaw, false, false, false, false, false, false);
	}
}
