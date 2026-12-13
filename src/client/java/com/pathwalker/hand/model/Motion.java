package com.pathwalker.hand.model;

/**
 * A turn of the view over time: how far it has come from where it started, in degrees, a given time after it was asked
 * for. Yaw grows to the right and pitch grows downward, as the game has them, so a motion is in the same terms as a
 * mouse moving across a desk. A recorded turn played back, a turn made up for a test and a turn planned from a profile
 * are all one of these.
 */
public interface Motion {
	double yawAt(double ms);

	double pitchAt(double ms);

	/** When the hand starts to move: before this the view is still. */
	double startMs();

	/** When the click is made. */
	double clickMs();

	/** When there is nothing more to play. */
	double endMs();
}
