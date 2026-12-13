package com.pathwalker.movement;

/**
 * Ticks on to a destination from any place, and which way is on: what the trajectory search charges a plan for where it
 * ends (field goals). E16's CostToGo (a window's corridor to a point 40 blocks along) and exp/guidance's GuidanceField (the
 * ground round the whole route to the destination, priced by the moves physics allows) both give it.
 */
public interface TimeField {
	/** Ticks on from (x, y, z), or NaN where the field has no value. */
	double ticks(double x, double y, double z);

	/** The way on from (x, y, z) as a unit (x, z), or null where there is none. */
	double[] downhill(double x, double y, double z);

	/** The height of the floor (x, y, z) stands on or would come down on, or NaN where the field doesn't say. */
	default double floorBelow(double x, double y, double z) {
		return Double.NaN;
	}
}
