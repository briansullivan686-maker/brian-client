package com.pathwalker.navigation;

/** How the player gets from one path point to the next. */
public enum MoveType {
	WALK,
	JUMP_UP,
	DROP,
	GAP_JUMP,
	SWIM,
	CLIMB;

	public boolean needsJump() {
		return this == JUMP_UP || this == GAP_JUMP;
	}
}
