package com.pathwalker.hand.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * The frames of a game, one after another, for seeing a turn the way a recording sees it: when each frame is drawn
 * (the time a recording writes beside it), and up to what moment it shows the movement (see Beat for why those two
 * are not the same).
 */
abstract class Game {
	/** Moves on to the next frame. When it is drawn, in milliseconds. */
	abstract double draw();

	/** The moment up to which the frame just drawn shows the movement. */
	abstract double shows();

	/**
	 * A made-up game with a hand at its mouse: it takes the mouse's movement on a steady beat, a frame about every
	 * frameMs, and draws the frame a moment later, a millisecond or so later still whenever a game tick's work came
	 * first (every 50 ms). What a frame shows is the hand's movement up to the beat.
	 */
	static Game pretend(double frameMs, double from, Random random) {
		return new Game() {
			private double beat = from - frameMs;
			private double tick = from + random.nextDouble() * 50.0;

			@Override
			double draw() {
				beat += frameMs * (1.0 + (random.nextDouble() - 0.5) * 0.002);
				// Every frame is drawn a moment after the beat, now and then a longer moment, and after a tick's work longer still.
				double late = random.nextDouble() * 0.06 + (random.nextInt(7) == 0 ? random.nextDouble() * 0.5 : 0.0);
				if (beat >= tick) {
					late += 0.8 + random.nextDouble() * 0.6;
					tick += 50.0;
				}
				return beat + late;
			}

			@Override
			double shows() {
				return beat;
			}
		};
	}

	/**
	 * A game whose frames come as the frames of these recorded turns came (the gaps between the frames of each, in
	 * milliseconds), with a turn being played in it the way the trainer plays one: read where the beat stood for each
	 * frame (Beat), which is all a player has to go on.
	 */
	static Game recorded(List<double[]> gaps, double from, Random random) {
		return new Game() {
			private final Beat beat = new Beat();
			private double[] turn = gaps.get(random.nextInt(gaps.size()));
			private int next;
			private double drawn = from - turn[0];
			private double shows;

			@Override
			double draw() {
				if (next >= turn.length) {
					turn = gaps.get(random.nextInt(gaps.size()));
					next = 0;
				}
				drawn += turn[next++];
				shows = beat.at(drawn);
				return drawn;
			}

			@Override
			double shows() {
				return shows;
			}
		};
	}

	/** The gaps between the frames of each of these recorded turns, for recorded(): turns of too few frames are left out. */
	static List<double[]> gaps(List<Move> moves) {
		List<double[]> gaps = new ArrayList<>();
		for (Move move : moves) {
			if (move == null || move.t == null || move.t.length < 20) {
				continue;
			}
			double[] turn = new double[move.t.length - 1];
			boolean sound = true;
			for (int f = 1; f < move.t.length; f++) {
				turn[f - 1] = move.t[f] - move.t[f - 1];
				sound &= turn[f - 1] > 0.0;
			}
			if (sound) {
				gaps.add(turn);
			}
		}
		return gaps;
	}
}
