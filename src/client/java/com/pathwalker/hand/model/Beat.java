package com.pathwalker.hand.model;

import java.util.Arrays;

/**
 * The steady beat a game takes the mouse's movement on, worked out from the moments its frames are drawn.
 *
 * A game takes what the mouse has sent once a frame, at the very start of the frame, and those moments come as evenly
 * as the screen refreshes. The frame itself is drawn a little later, and not always the same little: every twentieth
 * of a second the game does its tick's work first, and that frame comes out a millisecond or so late, with the next
 * one back on time. The recordings show it: a frame of 9.5 ms, then one of 7.2, among frames of 8.3, and the late
 * frame carrying no more of the hand's movement than any other, because the hand's movement was taken on the beat
 * and not when the frame was drawn.
 *
 * So a turn that is played by reading it at the moment each frame is drawn does something no hand does: its late
 * frames carry more movement. This gives the moment to read it at instead: where the beat stood for this frame. It
 * looks back over the last few frames, says for each where this frame would be had every frame since come after the
 * usual gap, and takes the middle one of those: the late frames are few and fall away, and what is left is the beat.
 * The usual gap is taken over the last second or so, where a late frame here and there makes no odds.
 *
 * Give it every frame in turn, in milliseconds on any clock. After a stall it starts afresh; when frames really do
 * come further apart for a while, it keeps within a part of a frame of them.
 */
public final class Beat {
	/** Frames looked back over for where this one would be: two game ticks' worth at 120 frames a second. */
	private static final int BACK = 12;
	/** Frames the usual gap is taken over. */
	private static final int KEPT = 121;
	/** A gap longer than this is a stall, in milliseconds. */
	private static final double STALL = 100.0;
	/** The beat is never taken to be more than this share of a frame behind the frame itself. */
	private static final double BEHIND = 0.75;

	private final double[] drawn = new double[KEPT];
	private final double[] from = new double[BACK];
	private int frames;
	private double last = Double.NEGATIVE_INFINITY;

	/** Where the beat stood for a frame drawn at this moment: this moment, or a little before it. Never earlier than the last answer. */
	public double at(double drawnMs) {
		if (frames > 0) {
			double gap = drawnMs - drawn[(frames - 1) % KEPT];
			if (!(gap > 0.0) || gap > STALL) {
				frames = 0;
				last = Double.NEGATIVE_INFINITY;
			}
		}
		drawn[frames++ % KEPT] = drawnMs;
		if (frames < 6) {
			last = drawnMs;
			return drawnMs;
		}
		int kept = Math.min(frames, KEPT);
		// The usual gap: the slope of the straight line through when the kept frames were drawn. One late frame hardly tilts it.
		double middle = 0.5 * (kept - 1);
		double mean = 0.0;
		for (int back = 0; back < kept; back++) {
			mean += drawn[(frames - 1 - back) % KEPT];
		}
		mean /= kept;
		double rise = 0.0;
		double run = 0.0;
		for (int back = 0; back < kept; back++) {
			rise += (middle - back) * (drawn[(frames - 1 - back) % KEPT] - mean);
			run += (middle - back) * (middle - back);
		}
		double usual = rise / run;
		int looked = Math.min(frames, BACK);
		for (int back = 0; back < looked; back++) {
			from[back] = drawn[(frames - 1 - back) % KEPT] + back * usual;
		}
		Arrays.sort(from, 0, looked);
		double beat = looked % 2 == 1 ? from[looked / 2] : 0.5 * (from[looked / 2 - 1] + from[looked / 2]);
		// A frame shows nothing later than itself, and the beat is never far behind it.
		last = Math.max(last, Math.clamp(beat, drawnMs - BEHIND * usual, drawnMs));
		return last;
	}
}
