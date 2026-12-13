package com.pathwalker.hand.model;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * A turn made new every time, by a network trained on this person's recorded turns (Train). No recording is played back.
 *
 * First the turn's pace is drawn (Pace): how long this one will take from setting off to the click, and how fast it
 * will get. Both come from what the hand did on recorded turns of about this size, blurred, so no two are the same.
 *
 * Then the network makes the movement. It is asked the same small question over and over, once for every 8
 * milliseconds of the turn: the view is this far from the mark, it has been moving like this, this much of the time is
 * left; what does the hand do next? Its answer is not one movement but the odds of each: whether the hand moves at all
 * in the next 8 ms, a spread of which way and how far if it does, and whether it clicks. One is drawn from those odds,
 * the view moves, and the question is asked again from where that leaves it. Because every step is drawn, two turns to
 * the same mark are never the same, and what was learned is the hand's habits (how it speeds up, how it slows as it
 * nears, how often it carries past and comes back, how long it rests before it clicks), not any one turn.
 *
 * Everything is worked in the turn's own terms: along the straight line from where the view starts to the mark, and
 * across it. The mark has a size, as a target does: the click may land anywhere within radius degrees of the middle,
 * and it does. A hand doesn't land dead on the middle, and a view that did every time would give itself away, so the
 * turn ends where in the mark the network's turn ended. Whoever asks for a turn says how far off the aim the click may
 * land (as wide as the thing aimed at allows), and gets a click somewhere within that.
 *
 * A network can fall short: the time it was given runs out with the view resting off the mark. What is left is then a
 * new, small turn to a mark in sight, with a pace of its own, and the network makes that too, as a hand has another go
 * (again() counts them). Only a turn still unfinished after several goes is finished by hand with a plain reach and a
 * click; helped() counts those, and training reports the share, which should be small.
 */
public final class TurnModel {
	/** The length of one step. Recordings are a frame every 8.4 ms or so, so this is about as fine as they go. */
	public static final double STEP_MS = 8.0;
	/** The smoothness at which a turn is left exactly as the hand makes it (plan). Each doubling from here halves its untidiness. */
	public static final double HANDS_OWN = 0.5;
	/** How many steps back the network is told the view's movement. */
	static final int HISTORY = 3;
	static final int FEATURES = 34;
	/** How much of each new step goes into the two running averages of the movement: about the last 40 ms and the last 120 ms. */
	private static final double RECENT = 1.0 - Math.exp(-STEP_MS / 40.0);
	private static final double LONGER = 1.0 - Math.exp(-STEP_MS / 120.0);
	/** How many goes at the mark a turn may have. */
	private static final int MOST_GOES = 4;
	/** The spread of where the view goes next is a mix of this many simple bumps. */
	static final int MIX = 5;
	static final int ANSWERS = 2 + MIX * 5;
	/** No bump is narrower than this: recorded movement comes in whole mouse counts, and a bump could otherwise shrink onto one for ever. */
	static final double NARROWEST = 0.05;
	/** A step under this share of a mouse count is the hand being still. */
	static final double MOVING = 0.25;
	/** A mark nearer than this is already under the crosshair: nothing to learn a turn from. */
	static final double SMALLEST = 0.3;
	private static final double LONGEST_MS = 6000.0;
	/** A step under this many mouse counts is the hand resting or creeping, not making a movement. */
	static final double CREEPING = 2.5;
	/**
	 * A turn may end this share of its size off the middle of the mark, when that is more than the mark's own size. The
	 * whole turn is stretched onto the middle afterwards (land), and a few parts in a hundred of stretch can't be seen.
	 */
	private static final double REACH = 0.05;

	public int version = 2;
	/** When it was trained, and on what. */
	public String trained = "";
	public int turns;
	public int sessions;
	/** What one mouse count turned the view in the recordings, in degrees. Movement is measured in these. */
	public double countDegrees = 0.075;
	/** The furthest the view may go in one step: a little over the furthest it ever did in the recordings. */
	public double fastestStep = 8.0;
	public Net net;
	public Latency reaction = new Latency();
	public Latency chain = new Latency();
	public Pace pace = new Pace();
	/**
	 * How widely each step is drawn from the spread the network gives: 1 is exactly as given. Training sets it to what
	 * makes the turns come out most like the kept-back real ones, since steps drawn one by one wobble a little more than a hand does.
	 */
	public double calm = 1.0;
	/**
	 * How far apart, in milliseconds, the turn's movement arrives at the game (Lumpy): what makes one frame get a little
	 * more of a turn and the next a little less. Training sets it to what makes the model's frames as uneven as the
	 * recorded ones.
	 */
	public double lumpMs = 0.5;
	/**
	 * How much the network's steps are evened out before the movement is handed over in lumps: nought is not at all,
	 * and every quarter is one more pass in which each step shares half of what it has over its two neighbours with
	 * them. The network learned its steps from recorded frames, where the mouse's lumps were already blurred into the
	 * movement, so it makes a blur of them too; left in, the lumps would be there twice, once blurred and once sharp.
	 * Training sets it to what makes a short frame follow a long one as often in the model's turns as in the recorded ones.
	 */
	public double even = 0.0;
	/** Whether, when it was trained, its turns passed for the person's own (see report). */
	public boolean passed;
	/** What the training found, in words. */
	public List<String> report = new ArrayList<>();

	private transient int planned;
	private transient int helped;
	private transient int again;

	private static final Gson GSON = new GsonBuilder().serializeSpecialFloatingPointValues().create();

	/**
	 * How long the hand waits before it sets off: a line through the recorded waits against the size of the turn, and
	 * what was left over each time. A wait is drawn by taking the line's value for this turn, adding one of the
	 * leftovers, and blurring it a little, so no wait comes out twice.
	 */
	public static final class Latency {
		public double base = 200.0;
		public double perLog;
		public double[] left = new double[0];
		public double blur;
		public double least;
		public double most = 1000.0;

		double draw(double amplitude, Random random) {
			if (left.length == 0) {
				return base;
			}
			return Math.clamp(base + perLog * Math.log(amplitude) + left[random.nextInt(left.length)] + blur * random.nextGaussian(), least, most);
		}

		static Latency fit(List<double[]> sizeAndWait, double floor, double fallback) {
			Latency latency = new Latency();
			latency.base = fallback;
			latency.least = floor;
			int n = sizeAndWait.size();
			if (n < 4) {
				return latency;
			}
			double meanSize = 0.0;
			double meanWait = 0.0;
			for (double[] pair : sizeAndWait) {
				meanSize += Math.log(pair[0]) / n;
				meanWait += pair[1] / n;
			}
			double top = 0.0;
			double bottom = 0.0;
			for (double[] pair : sizeAndWait) {
				top += (Math.log(pair[0]) - meanSize) * (pair[1] - meanWait);
				bottom += (Math.log(pair[0]) - meanSize) * (Math.log(pair[0]) - meanSize);
			}
			latency.perLog = bottom > 1.0E-9 ? top / bottom : 0.0;
			latency.base = meanWait - latency.perLog * meanSize;
			latency.left = new double[n];
			double[] waits = new double[n];
			double square = 0.0;
			for (int i = 0; i < n; i++) {
				double[] pair = sizeAndWait.get(i);
				latency.left[i] = pair[1] - latency.base - latency.perLog * Math.log(pair[0]);
				waits[i] = pair[1];
				square += latency.left[i] * latency.left[i] / n;
			}
			latency.blur = 0.5 * 1.06 * Math.sqrt(square) * Math.pow(n, -0.2);
			java.util.Arrays.sort(waits);
			latency.least = Math.max(floor, waits[0] - 15.0);
			// The slowest few are the hand looking for the mark, not waiting to set off.
			latency.most = waits[Math.min(n - 1, (int) Math.floor(0.95 * n))] + 50.0;
			return latency;
		}
	}

	/**
	 * The pace of a turn: how long it takes from setting off to the click, and the furthest the view goes in one step of
	 * it. Both are drawn before the turn is made, from what this hand did on recorded turns of about the same size. A
	 * line through all the recorded turns gives the usual figure for this size of turn, kind of mark and size of mark;
	 * then one recorded turn of about this size is picked, and how far it was from its own usual figure is added,
	 * blurred a little. So time and speed go together as they did in a real turn (a brisk one is both short and fast),
	 * the spread is the hand's own at that size, and no pace comes out twice.
	 */
	public static final class Pace {
		/**
		 * Log of the milliseconds, and log of the degrees in the fastest step: [0] + [1] log(size) + [3] radius of the mark
		 * + [5] radius x log(size), and + [2] + [4] log(size) if the mark was in sight. (The size of the mark matters a
		 * great deal to a small turn and hardly at all to a big one, so it has to be allowed to change with the size.)
		 */
		public double[] time = {Math.log(600.0), 0.0, 0.0, 0.0, 0.0, 0.0};
		public double[] speed = {0.0, 0.0, 0.0, 0.0, 0.0, 0.0};
		/** Each recorded turn: the log of its size, whether its mark was in sight, the radius of its mark, and how far its time and speed were from the lines. */
		public double[] size = new double[0];
		public boolean[] inSight = new boolean[0];
		public double[] mark = new double[0];
		public double[] timeOff = new double[0];
		public double[] speedOff = new double[0];
		/** How much a drawn pace is blurred, as a share of how much the recorded turns it is drawn from differ among themselves. */
		public double blur = 0.3;
		public double leastMs = 60.0;
		public double mostMs = 5000.0;
		/** How near in size a recorded turn must be to be drawn on (as a share of the size, roughly), and how much a turn of the other kind counts. */
		public double window = 0.2;
		public double otherKind = 0.3;
		/** How near in radius a recorded turn's mark must be for it to be drawn on, in degrees. */
		public double markWindow = 0.5;

		/** {steps from setting off to the click, degrees in the fastest step}. */
		double[] draw(double amplitude, boolean chain, double radius, Random random) {
			double at = Math.log(amplitude);
			double logMs = line(time, at, chain, radius);
			double logFast = line(speed, at, chain, radius);
			int n = size.length;
			if (n > 0) {
				double nearest = Double.MAX_VALUE;
				for (int i = 0; i < n; i++) {
					nearest = Math.min(nearest, Math.abs(size[i] - at));
				}
				// Turns within about a third as big again, and of the same kind for choice. Measured from the nearest, so
				// a size beyond anything recorded still has turns to draw on.
				double[] weight = new double[n];
				double total = 0.0;
				for (int i = 0; i < n; i++) {
					double off = (Math.abs(size[i] - at) - nearest) / window;
					double markOff = (mark[i] - radius) / markWindow;
					weight[i] = Math.exp(-0.5 * (off * off + markOff * markOff)) * (inSight[i] == chain ? 1.0 : otherKind);
					total += weight[i];
				}
				double pick = random.nextDouble() * total;
				int chosen = n - 1;
				for (int i = 0; i < n; i++) {
					pick -= weight[i];
					if (pick <= 0.0) {
						chosen = i;
						break;
					}
				}
				// Blurred by a share of how much the turns being drawn on differ among themselves: this hand's small turns
				// vary in time far more than its big ones, and one blur for all would smear the steady ones. (How much the
				// middle half of them differ: the odd turn that took an age, looking for the mark, says nothing about the rest.)
				logMs += timeOff[chosen] + blur * middleHalf(timeOff, weight, total) / 1.349 * random.nextGaussian();
				logFast += speedOff[chosen] + blur * middleHalf(speedOff, weight, total) / 1.349 * random.nextGaussian();
			}
			int steps = Math.max(4, (int) Math.round(Math.clamp(Math.exp(logMs), leastMs, mostMs) / STEP_MS));
			// A turn can't be over in less time than its top speed takes to cover it.
			double fastest = Math.max(Math.exp(logFast), 1.4 * amplitude / steps);
			return new double[] {steps, fastest};
		}

		/** The width of the middle half of these values, each counting for its weight. */
		private static double middleHalf(double[] values, double[] weight, double total) {
			Integer[] order = new Integer[values.length];
			for (int i = 0; i < order.length; i++) {
				order[i] = i;
			}
			java.util.Arrays.sort(order, java.util.Comparator.comparingDouble(i -> values[i]));
			double low = Double.NaN;
			double high = values[order[order.length - 1]];
			double passed = 0.0;
			for (int i : order) {
				passed += weight[i];
				if (Double.isNaN(low) && passed >= 0.25 * total) {
					low = values[i];
				}
				if (passed >= 0.75 * total) {
					high = values[i];
					break;
				}
			}
			return Double.isNaN(low) ? 0.0 : high - low;
		}

		private static double line(double[] by, double logSize, boolean chain, double radius) {
			return by[0] + by[1] * logSize + (chain ? by[2] + by[4] * logSize : 0.0) + by[3] * radius + by[5] * radius * logSize;
		}

		static Pace fit(List<Example> examples) {
			Pace pace = new Pace();
			int n = examples.size();
			if (n < 8) {
				return pace;
			}
			double[][] rows = new double[n][];
			double[] ms = new double[n];
			double[] fast = new double[n];
			pace.leastMs = Double.MAX_VALUE;
			pace.mostMs = 0.0;
			for (int i = 0; i < n; i++) {
				Example example = examples.get(i);
				double logSize = Math.log(example.amplitude());
				rows[i] = new double[] {1.0, logSize, example.chain ? 1.0 : 0.0, example.radius, example.chain ? logSize : 0.0, example.radius * logSize};
				double took = (example.x.length - 1) * STEP_MS;
				ms[i] = Math.log(took);
				fast[i] = Math.log(example.fastest());
				pace.leastMs = Math.min(pace.leastMs, 0.85 * took);
				pace.mostMs = Math.max(pace.mostMs, 1.15 * took);
			}
			pace.time = through(rows, ms);
			pace.speed = through(rows, fast);
			pace.size = new double[n];
			pace.inSight = new boolean[n];
			pace.mark = new double[n];
			pace.timeOff = new double[n];
			pace.speedOff = new double[n];
			for (int i = 0; i < n; i++) {
				pace.size[i] = rows[i][1];
				pace.inSight[i] = rows[i][2] > 0.5;
				pace.mark[i] = rows[i][3];
				pace.timeOff[i] = ms[i] - line(pace.time, rows[i][1], pace.inSight[i], rows[i][3]);
				pace.speedOff[i] = fast[i] - line(pace.speed, rows[i][1], pace.inSight[i], rows[i][3]);
			}
			return pace;
		}

		/** The line of best fit: what to multiply each column of the rows by so that they add up nearest to the values. */
		private static double[] through(double[][] rows, double[] values) {
			int width = rows[0].length;
			double[][] sums = new double[width][width + 1];
			for (int i = 0; i < rows.length; i++) {
				for (int a = 0; a < width; a++) {
					for (int b = 0; b < width; b++) {
						sums[a][b] += rows[i][a] * rows[i][b];
					}
					sums[a][width] += rows[i][a] * values[i];
				}
			}
			for (int a = 0; a < width; a++) {
				// So that a column that never varied (every mark the same size, say) simply counts for nothing.
				sums[a][a] += 1.0E-6 * rows.length;
			}
			for (int a = 0; a < width; a++) {
				int best = a;
				for (int r = a + 1; r < width; r++) {
					if (Math.abs(sums[r][a]) > Math.abs(sums[best][a])) {
						best = r;
					}
				}
				double[] swap = sums[a];
				sums[a] = sums[best];
				sums[best] = swap;
				for (int r = 0; r < width; r++) {
					if (r != a) {
						double by = sums[r][a] / sums[a][a];
						for (int c = a; c <= width; c++) {
							sums[r][c] -= by * sums[a][c];
						}
					}
				}
			}
			double[] out = new double[width];
			for (int a = 0; a < width; a++) {
				out[a] = sums[a][width] / sums[a][a];
			}
			return out;
		}
	}

	/** One recorded turn in the turn's own terms: where the view was every step from setting off until the click. */
	static final class Example {
		double goalYaw;
		double goalPitch;
		double radius;
		boolean chain;
		double latencyMs;
		/** Along the line to the mark and across it, in degrees. x[0], y[0] is where the hand set off: nought. */
		double[] x = new double[0];
		double[] y = new double[0];

		double amplitude() {
			return Math.hypot(goalYaw, goalPitch);
		}

		/** The furthest the view went in one step. */
		double fastest() {
			double fastest = 1.0E-3;
			for (int k = 1; k < x.length; k++) {
				fastest = Math.max(fastest, Math.hypot(x[k] - x[k - 1], y[k] - y[k - 1]));
			}
			return fastest;
		}
	}

	/** Puts a recorded turn in the turn's own terms. Null when it can't be learned from. */
	static Example example(Move move, Shape shape) {
		if (move == null || shape == null) {
			return null;
		}
		// The mark is recorded from the view when it became the one to click; the hand may have set off from elsewhere.
		double offYaw = Shape.read(move.t, move.yaw, move.clickMs) - shape.endYaw;
		double offPitch = Shape.read(move.t, move.pitch, move.clickMs) - shape.endPitch;
		double goalYaw = move.targetYaw - offYaw;
		double goalPitch = move.targetPitch - offPitch;
		// The game counts yaw on past a full circle, so the mark can be written a whole turn out from where the hand
		// went (older recordings), and the hand can have gone the long way round. Either way: the mark is where the click was.
		while (goalYaw - shape.endYaw > 180.0) {
			goalYaw -= 360.0;
		}
		while (goalYaw - shape.endYaw < -180.0) {
			goalYaw += 360.0;
		}
		double radius = move.radius > 0.0 ? move.radius : 1.5;
		// Looking steeply up or down, a degree of yaw is less than a degree across the view, so a click can count as a
		// hit while the mouse is further than the radius from the middle. To the hand, the mark is then nearer its click.
		double missYaw = goalYaw - shape.endYaw;
		double missPitch = goalPitch - shape.endPitch;
		double miss = Math.hypot(missYaw, missPitch);
		if (miss > 0.9 * radius) {
			goalYaw = shape.endYaw + missYaw * 0.9 * radius / miss;
			goalPitch = shape.endPitch + missPitch * 0.9 * radius / miss;
		}
		double amplitude = Math.hypot(goalYaw, goalPitch);
		if (amplitude < SMALLEST) {
			return null;
		}
		int every = (int) Math.round(STEP_MS / Shape.STEP_MS);
		int steps = (int) Math.ceil(shape.clickAtMs / STEP_MS);
		if (steps < 2 || steps * every >= shape.yaw.length) {
			return null;
		}
		Example example = new Example();
		example.goalYaw = goalYaw;
		example.goalPitch = goalPitch;
		example.radius = radius;
		example.chain = "chain".equals(shape.kind);
		example.latencyMs = shape.latencyMs;
		example.x = new double[steps + 1];
		example.y = new double[steps + 1];
		double cos = goalYaw / amplitude;
		double sin = goalPitch / amplitude;
		for (int k = 0; k <= steps; k++) {
			double yaw = shape.yaw[k * every];
			double pitch = shape.pitch[k * every];
			example.x[k] = yaw * cos + pitch * sin;
			example.y[k] = -yaw * sin + pitch * cos;
		}
		return example;
	}

	/**
	 * Where a turn has got to, and what the network is told about it. The same code keeps this for a recorded turn in
	 * training and for a turn being drawn, so the network is asked in use exactly what it was asked in training.
	 */
	static final class State {
		final double amplitude;
		final double radius;
		final boolean chain;
		final double cos;
		final double sin;
		final double count;
		/** The turn's pace: how many steps it is to take from setting off to the click, and the furthest it goes in one. */
		final int planSteps;
		final double planFastest;
		double x;
		double y;
		final double[] wentX = new double[HISTORY];
		final double[] wentY = new double[HISTORY];
		/** The movement lately, averaged: what lets the next step carry on a movement rather than start afresh each time. */
		double recentX;
		double recentY;
		double longerX;
		double longerY;
		int step;
		/** Steps in a row the hand has been still, and steps in a row the view has been on the mark. */
		int still;
		int inside;
		/** Steps in a row without a real movement: a rest keeps counting through the odd twitch of a count or two. */
		int slow;
		double fastest;
		double path;

		State(double amplitude, double radius, boolean chain, double cos, double sin, double count, int planSteps, double planFastest) {
			this.amplitude = amplitude;
			this.radius = radius;
			this.chain = chain;
			this.cos = cos;
			this.sin = sin;
			this.count = count;
			this.planSteps = Math.max(1, planSteps);
			this.planFastest = planFastest;
		}

		static State of(Example example, double count) {
			double amplitude = example.amplitude();
			return new State(amplitude, example.radius, example.chain, example.goalYaw / amplitude, example.goalPitch / amplitude, count, example.x.length - 1, example.fastest());
		}

		double left() {
			return Math.hypot(amplitude - x, y);
		}

		void describe(double[] f) {
			double along = amplitude - x;
			double across = -y;
			double left = Math.hypot(along, across);
			int i = 0;
			f[i++] = Math.log(amplitude) / 5.0;
			f[i++] = radius / 2.5;
			f[i++] = chain ? 1.0 : 0.0;
			f[i++] = cos;
			f[i++] = sin;
			f[i++] = Math.clamp(along / amplitude, -2.0, 2.0);
			f[i++] = Math.clamp(across / amplitude, -2.0, 2.0);
			f[i++] = asinh(along / radius) / 5.0;
			f[i++] = asinh(across / radius) / 5.0;
			f[i++] = left <= radius ? 1.0 : 0.0;
			for (int h = 0; h < HISTORY; h++) {
				f[i++] = asinh(wentX[h] / count) / 5.0;
				f[i++] = asinh(wentY[h] / count) / 5.0;
			}
			f[i++] = Math.min(3.0, step * STEP_MS / 1000.0);
			f[i++] = Math.min(1.5, still * STEP_MS / 200.0);
			f[i++] = Math.min(1.5, inside * STEP_MS / 200.0);
			f[i++] = asinh(fastest / count) / 5.0;
			f[i++] = Math.min(3.0, path / amplitude);
			f[i++] = Math.min(2.0, left / amplitude);
			f[i++] = asinh(recentX / count) / 5.0;
			f[i++] = asinh(recentY / count) / 5.0;
			f[i++] = asinh(longerX / count) / 5.0;
			f[i++] = asinh(longerY / count) / 5.0;
			// The pace: how much of the turn's time is left (as a share, and close up as it runs out), how long the whole
			// turn is to be, and how fast it is to get.
			double stepsLeft = Math.max(0, planSteps - step);
			f[i++] = stepsLeft / planSteps;
			f[i++] = Math.min(3.0, stepsLeft * STEP_MS / 200.0);
			f[i++] = Math.log(planSteps * STEP_MS / 1000.0) / 2.0;
			f[i++] = asinh(planFastest / count) / 5.0;
			f[i++] = Math.min(1.5, slow * STEP_MS / 400.0);
			// Where the view is in widths of the mark, plainly, for homing in on it: the squeezed figures above run the
			// last width or two together.
			f[i++] = Math.clamp(along / radius, -3.0, 3.0) / 3.0;
			f[i++] = Math.clamp(across / radius, -3.0, 3.0) / 3.0;
			f[i] = Math.min(3.0, left / radius) / 3.0;
		}

		void move(double dx, double dy) {
			for (int h = HISTORY - 1; h > 0; h--) {
				wentX[h] = wentX[h - 1];
				wentY[h] = wentY[h - 1];
			}
			wentX[0] = dx;
			wentY[0] = dy;
			recentX += (dx - recentX) * RECENT;
			recentY += (dy - recentY) * RECENT;
			longerX += (dx - longerX) * LONGER;
			longerY += (dy - longerY) * LONGER;
			x += dx;
			y += dy;
			step++;
			double far = Math.hypot(dx, dy);
			path += far;
			fastest = Math.max(fastest, far);
			still = far > MOVING * count ? 0 : still + 1;
			slow = far > CREEPING * count ? 0 : slow + 1;
			inside = left() <= radius ? inside + 1 : 0;
		}
	}

	/**
	 * How wrong the network's answer was for one recorded step, and (in slope) how the wrongness changes with each value
	 * of the answer. went is the step actually taken, in mouse counts squeezed by asinh so that a crawl and a flick are
	 * both a sensible size; moved is whether the hand moved at all; clicked is whether the click came in this step.
	 */
	static double loss(double[] answer, double wentX, double wentY, boolean moved, boolean clicked, double[] slope) {
		java.util.Arrays.fill(slope, 0.0);
		double loss = 0.0;
		// Clicking, and moving at all: each a yes or no.
		double click = answer[0];
		loss += softplus(click) - (clicked ? click : 0.0);
		slope[0] = sigmoid(click) - (clicked ? 1.0 : 0.0);
		double move = answer[1];
		loss += softplus(move) - (moved ? move : 0.0);
		slope[1] = sigmoid(move) - (moved ? 1.0 : 0.0);
		if (!moved) {
			return loss;
		}
		// Where it went: how likely the mix of bumps made the step that was taken.
		double top = Double.NEGATIVE_INFINITY;
		for (int i = 0; i < MIX; i++) {
			top = Math.max(top, answer[2 + i * 5]);
		}
		double total = 0.0;
		for (int i = 0; i < MIX; i++) {
			total += Math.exp(answer[2 + i * 5] - top);
		}
		double logTotal = top + Math.log(total);
		double[] logJoint = new double[MIX];
		double best = Double.NEGATIVE_INFINITY;
		for (int i = 0; i < MIX; i++) {
			int at = 2 + i * 5;
			double wideX = NARROWEST + softplus(answer[at + 3]);
			double wideY = NARROWEST + softplus(answer[at + 4]);
			double offX = (wentX - answer[at + 1]) / wideX;
			double offY = (wentY - answer[at + 2]) / wideY;
			logJoint[i] = answer[at] - logTotal - Math.log(wideX) - Math.log(wideY) - 0.5 * (offX * offX + offY * offY) - Math.log(2.0 * Math.PI);
			best = Math.max(best, logJoint[i]);
		}
		double sum = 0.0;
		for (int i = 0; i < MIX; i++) {
			sum += Math.exp(logJoint[i] - best);
		}
		double logLikely = best + Math.log(sum);
		loss -= logLikely;
		for (int i = 0; i < MIX; i++) {
			int at = 2 + i * 5;
			double share = Math.exp(answer[at] - logTotal);
			double owned = Math.exp(logJoint[i] - logLikely);
			double wideX = NARROWEST + softplus(answer[at + 3]);
			double wideY = NARROWEST + softplus(answer[at + 4]);
			double offX = (wentX - answer[at + 1]) / wideX;
			double offY = (wentY - answer[at + 2]) / wideY;
			slope[at] = share - owned;
			slope[at + 1] = -owned * offX / wideX;
			slope[at + 2] = -owned * offY / wideY;
			slope[at + 3] = owned * (1.0 - offX * offX) / wideX * sigmoid(answer[at + 3]);
			slope[at + 4] = owned * (1.0 - offY * offY) / wideY * sigmoid(answer[at + 4]);
		}
		return loss;
	}

	/** How many turns have been drawn. */
	public int planned() {
		return planned;
	}

	/** How many of them the network left unfinished, so that they were finished by hand: a plain reach, a rest, a click. */
	public int helped() {
		return helped;
	}

	/** How many of them took more than one go at the mark. */
	public int again() {
		return again;
	}

	/**
	 * A new turn of this many degrees of yaw and pitch from where the view is now, to a mark that counts as hit within
	 * radius degrees of its middle. The motion includes the wait before the hand sets off and says when the click
	 * comes; at that moment the view is within radius degrees of the asked-for turn, off the middle by as much and to
	 * the side that this turn happened to end, as a hand's click is. (A radius of nought gives the aim itself, to the
	 * nearest mouse count.) kind is "reaction" for a mark that has only just appeared and "chain" for one that was
	 * already in sight.
	 *
	 * The view moves in whole mouse counts and unevenly from frame to frame, as a hand's does through a mouse (Lumpy).
	 *
	 * A turn can take more than one go. When the time the turn was given has run out and the view has come to rest off
	 * the mark, what is left is a new, small turn from where it stands, to a mark already in sight, and the network is
	 * asked for that, after the short rest a hand takes before any such turn: the same thing a hand does when its first
	 * reach falls short. So a correction is the network's own small turn, which it knows well, and not a state it was
	 * never shown.
	 */
	public Motion plan(double yaw, double pitch, String kind, double radius, Random random) {
		return plan(yaw, pitch, kind, radius, HANDS_OWN, 1.0, random);
	}

	/**
	 * The same turn, smoother or faster than the hand makes it. Both settings are plain multipliers, and the trainer
	 * offers 0.5 to 2 of each, beginning at 1 (Settings).
	 *
	 * Smoothness. A hand's turn is not tidy. It carries past the mark and comes back, falls a little short and creeps
	 * in, bends off the straight line, and its speed has humps in it. The clean version of a turn is that turn's own
	 * main burst, with its own pace and its own way of speeding up and slowing down, but straight along the line to
	 * where the click lands, ending on that spot and resting there until the click: no carrying past, no corrections,
	 * no wobble. How far a turn is from its clean version, at every moment, is its untidiness. At a smoothness of 0.5
	 * (HANDS_OWN) all of it is left, and the turn is the hand's own. Each doubling halves it: at 1 the turn carries
	 * past half as far, bends half as much and corrects half as much, and at 2 a quarter; the higher the smoothness,
	 * the nearer the clean turn. It is still a different turn every time, since it is made from one the network has
	 * just made, and it clicks at the same moment in the same place. What changes is how tidily the view gets there.
	 *
	 * Speed. At 1 the turn takes the time the hand takes. The whole turn is played in 1/speed of that: the wait before
	 * the hand sets off, the movement, the rest on the mark and the click. At 2 the click comes in half the time and
	 * the view moves twice as fast; at 0.5 it is the other way about. The path and the place of the click are the
	 * same. The lumps the movement arrives in (Lumpy) are the mouse's doing and not the hand's, so they keep their own
	 * timing.
	 */
	public Motion plan(double yaw, double pitch, String kind, double radius, double smoothness, double speed, Random random) {
		planned++;
		// The recordings' marks were 1 to 2.5 degrees; a size far outside that is one the network knows nothing about.
		double size = Math.clamp(radius, 0.75, 3.0);
		int most = (int) (LONGEST_MS / STEP_MS);
		double[] yaws = new double[most + 400];
		double[] pitches = new double[most + 400];
		int n = 1;
		double[] told = new double[FEATURES];
		double[] went = new double[2];
		double atYaw = 0.0;
		double atPitch = 0.0;
		boolean clicked = false;
		boolean inSight = "chain".equals(kind);
		int goes = 0;
		while (!clicked && goes < MOST_GOES && n <= most) {
			goes++;
			double fromYaw = atYaw;
			double fromPitch = atPitch;
			double far = Math.hypot(yaw - fromYaw, pitch - fromPitch);
			double amplitude = Math.max(SMALLEST, far);
			double cos = far < 1.0E-9 ? 1.0 : (yaw - fromYaw) / far;
			double sin = far < 1.0E-9 ? 0.0 : (pitch - fromPitch) / far;
			if (goes > 1) {
				int rest = (int) Math.round(chain.draw(amplitude, random) / STEP_MS);
				for (int s = 0; s < rest && n <= most; s++) {
					yaws[n] = atYaw;
					pitches[n] = atPitch;
					n++;
				}
			}
			double[] pace = this.pace.draw(amplitude, inSight, size, random);
			State state = new State(amplitude, size, inSight, cos, sin, countDegrees, (int) pace[0], pace[1]);
			// Once the time is up, how long the view rests on the mark before the click.
			int rest = 3 + random.nextInt(10);
			double near = Math.max(size, REACH * amplitude);
			while (n <= most) {
				state.describe(told);
				double[] answer = net.run(told);
				went[0] = 0.0;
				went[1] = 0.0;
				if (random.nextDouble() < sigmoid(answer[1])) {
					draw(answer, random, went);
				}
				boolean click = random.nextDouble() < sigmoid(answer[0]);
				state.move(went[0], went[1]);
				atYaw = fromYaw + state.x * cos - state.y * sin;
				atPitch = fromPitch + state.x * sin + state.y * cos;
				yaws[n] = atYaw;
				pitches[n] = atPitch;
				n++;
				boolean over = state.step > state.planSteps;
				// The network's click counts while the turn is within its time, on the mark, and not in full flight.
				// Past its time the network was never shown what to do, so the rule is plain: on the mark and at rest, click.
				boolean on = state.left() <= near;
				if (on && (over ? state.slow >= rest : click && Math.hypot(went[0], went[1]) < 6.0 * countDegrees)) {
					clicked = true;
					break;
				}
				// Out of time and resting off the mark, far out of time, or gone astray: this go is over.
				if (over && !on && state.slow >= 3 || state.step > state.planSteps + 60 || Math.abs(state.x) > 3.0 * amplitude + 20.0
					|| Math.abs(state.y) > 2.0 * amplitude + 20.0) {
					break;
				}
			}
			inSight = true;
		}
		if (goes > 1) {
			again++;
		}
		if (!clicked) {
			helped++;
			n = finish(yaws, pitches, n, yaw, pitch, size, random);
		}
		yaws = java.util.Arrays.copyOf(yaws, n);
		pitches = java.util.Arrays.copyOf(pitches, n);
		evened(yaws, even);
		evened(pitches, even);
		// Where in the mark the click lands is the hand's own: as far from the middle, and to the same side, as this turn
		// ended from the middle of the mark the network was aiming at, in proportion to the size of mark asked for.
		double allowed = Math.max(0.0, radius);
		double offYaw = (yaws[n - 1] - yaw) * allowed / size;
		double offPitch = (pitches[n - 1] - pitch) * allowed / size;
		double off = Math.hypot(offYaw, offPitch);
		// Kept a little inside the edge: the click itself comes out a whole mouse count from where the turn began.
		double inside = Math.max(0.0, Math.min(0.95 * allowed, allowed - 0.75 * countDegrees));
		if (off > inside && off > 0.0) {
			offYaw *= inside / off;
			offPitch *= inside / off;
		}
		land(yaws, pitches, yaw + offYaw, pitch + offPitch);
		// What is left of the untidiness is HANDS_OWN / smoothness of it, so this share of the way to the clean turn:
		// nought at 0.5, a half at 1, three quarters at 2. A smoothness or a speed that is no number is the hand's own.
		double tidier = smoothness > 0.0 ? 1.0 - HANDS_OWN / Math.max(0.25 * HANDS_OWN, smoothness) : 0.0;
		if (tidier != 0.0) {
			smoothed(yaws, pitches, tidier);
		}
		double faster = speed > 0.0 ? Math.clamp(speed, 0.1, 10.0) : 1.0;
		double wait = Math.max(0.0, ("chain".equals(kind) ? chain : reaction).draw(Math.max(SMALLEST, Math.hypot(yaw, pitch)), random)) / faster;
		double stepMs = STEP_MS / faster;
		return new Lumpy(new Sampled(wait, stepMs, yaws, pitches, wait + (n - 1) * stepMs), lumpMs, countDegrees, random);
	}

	/**
	 * Draws a turn this share of the way towards its own clean version (see plan); a share below nought moves it as far
	 * the other way, which makes it untidier than it was. The clean version goes straight along
	 * the line from where the turn starts to where it ends, and how far along it is at each step is how far along the
	 * turn itself has ever been by then, so it never comes back. The turn's main burst (up to where the view first comes
	 * to rest after its fastest step) is stretched or shrunk a little so that it ends on the spot; a burst that fell
	 * well short or went well past is left as it is, and the clean version then keeps the turn's second go. The humps
	 * in its speed are evened out.
	 */
	private void smoothed(double[] yaws, double[] pitches, double share) {
		int last = yaws.length - 1;
		double endYaw = yaws[last];
		double endPitch = pitches[last];
		double squared = endYaw * endYaw + endPitch * endPitch;
		if (last < 2 || squared < 1.0E-12) {
			return;
		}
		double[] clean = new double[last + 1];
		double[] step = new double[last + 1];
		int fastest = 0;
		for (int k = 1; k <= last; k++) {
			clean[k] = Math.max(clean[k - 1], (yaws[k] * endYaw + pitches[k] * endPitch) / squared);
			step[k] = Math.hypot(yaws[k] - yaws[k - 1], pitches[k] - pitches[k - 1]);
			if (step[k] > step[fastest]) {
				fastest = k;
			}
		}
		int rest = last;
		double slow = Math.max(0.08 * step[fastest], 1.5 * countDegrees);
		for (int k = fastest + 1; k <= last; k++) {
			if (step[k] < slow) {
				rest = k;
				break;
			}
		}
		double reached = clean[rest];
		double stretch = reached >= 0.8 && reached <= 1.25 ? 1.0 / reached : 1.0;
		for (int k = 0; k <= last; k++) {
			clean[k] = Math.min(1.0, clean[k] * stretch);
		}
		clean[last] = 1.0;
		evened(clean, 3.0);
		for (int k = 1; k < last; k++) {
			yaws[k] += share * (endYaw * clean[k] - yaws[k]);
			pitches[k] += share * (endPitch * clean[k] - pitches[k]);
		}
	}

	/** Evens a path out, leaving its two ends where they are: every step gives a share of what it has over its neighbours to them, a quarter at most in one pass. */
	private static void evened(double[] path, double share) {
		if (share <= 0.0) {
			return;
		}
		int times = (int) Math.ceil(share / 0.25);
		double by = share / times;
		for (int again = 0; again < times; again++) {
			double before = path[0];
			for (int i = 1; i + 1 < path.length; i++) {
				double here = path[i];
				path[i] = here + by * (before - 2.0 * here + path[i + 1]);
				before = here;
			}
		}
	}

	/** Draws one step from the mix of bumps in an answer. */
	private void draw(double[] answer, Random random, double[] went) {
		double top = Double.NEGATIVE_INFINITY;
		for (int i = 0; i < MIX; i++) {
			top = Math.max(top, answer[2 + i * 5]);
		}
		double[] share = new double[MIX];
		double total = 0.0;
		for (int i = 0; i < MIX; i++) {
			share[i] = Math.exp(answer[2 + i * 5] - top);
			total += share[i];
		}
		double pick = random.nextDouble() * total;
		int chosen = MIX - 1;
		for (int i = 0; i < MIX; i++) {
			pick -= share[i];
			if (pick <= 0.0) {
				chosen = i;
				break;
			}
		}
		int at = 2 + chosen * 5;
		// Never from the far tails of a bump: that is where a network's guess is worth least.
		double x = answer[at + 1] + (NARROWEST + softplus(answer[at + 3])) * calm * Math.clamp(random.nextGaussian(), -2.5, 2.5);
		double y = answer[at + 2] + (NARROWEST + softplus(answer[at + 4])) * calm * Math.clamp(random.nextGaussian(), -2.5, 2.5);
		double dx = countDegrees * Math.sinh(Math.clamp(x, -12.0, 12.0));
		double dy = countDegrees * Math.sinh(Math.clamp(y, -12.0, 12.0));
		double far = Math.hypot(dx, dy);
		if (far > fastestStep) {
			dx *= fastestStep / far;
			dy *= fastestStep / far;
		}
		went[0] = dx;
		went[1] = dy;
	}

	/** Finishes a turn the network left unfinished: a plain reach onto the mark if the view isn't on it, a short rest, the click. */
	private static int finish(double[] yaws, double[] pitches, int n, double yaw, double pitch, double radius, Random random) {
		double fromYaw = yaws[n - 1];
		double fromPitch = pitches[n - 1];
		if (Math.hypot(yaw - fromYaw, pitch - fromPitch) > 0.6 * radius) {
			double toYaw = yaw + radius * 0.3 * Math.clamp(random.nextGaussian(), -1.5, 1.5);
			double toPitch = pitch + radius * 0.3 * Math.clamp(random.nextGaussian(), -1.5, 1.5);
			double far = Math.hypot(toYaw - fromYaw, toPitch - fromPitch);
			int steps = Math.max(4, (int) Math.ceil((90.0 + 70.0 * Math.log(1.0 + far / 2.0) / Math.log(2.0)) / STEP_MS));
			for (int s = 1; s <= steps && n < yaws.length - 30; s++) {
				double u = s / (double) steps;
				double done = u * u * u * (10.0 + u * (-15.0 + 6.0 * u));
				yaws[n] = fromYaw + (toYaw - fromYaw) * done;
				pitches[n] = fromPitch + (toPitch - fromPitch) * done;
				n++;
			}
		}
		int rest = (int) Math.round((60.0 + random.nextDouble() * 100.0) / STEP_MS);
		for (int s = 0; s < rest && n < yaws.length; s++) {
			yaws[n] = yaws[n - 1];
			pitches[n] = pitches[n - 1];
			n++;
		}
		return n;
	}

	/**
	 * Puts the last point of a turn exactly where it is to land. The turn ended somewhere near; turning and stretching
	 * the whole of it by the small amount that moves that point there keeps it the same movement.
	 * A turn that barely left where it started can't be stretched onto anything, and is slid there instead.
	 */
	private static void land(double[] yaws, double[] pitches, double yaw, double pitch) {
		int last = yaws.length - 1;
		double endYaw = yaws[last];
		double endPitch = pitches[last];
		double asked = Math.hypot(yaw, pitch);
		double squared = endYaw * endYaw + endPitch * endPitch;
		if (asked > 1.0E-6 && Math.sqrt(squared) > 0.5 * asked) {
			double real = (yaw * endYaw + pitch * endPitch) / squared;
			double imaginary = (pitch * endYaw - yaw * endPitch) / squared;
			for (int k = 0; k <= last; k++) {
				double a = yaws[k];
				double b = pitches[k];
				yaws[k] = a * real - b * imaginary;
				pitches[k] = a * imaginary + b * real;
			}
		} else {
			for (int k = 0; k <= last; k++) {
				double u = last == 0 ? 1.0 : k / (double) last;
				double done = u * u * u * (10.0 + u * (-15.0 + 6.0 * u));
				yaws[k] += (yaw - endYaw) * done;
				pitches[k] += (pitch - endPitch) * done;
			}
		}
		yaws[last] = yaw;
		pitches[last] = pitch;
	}

	public void write(Path file) throws IOException {
		Files.createDirectories(file.getParent());
		try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
			GSON.toJson(this, writer);
		}
	}

	public static TurnModel read(Path file) throws IOException {
		try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			TurnModel model = GSON.fromJson(reader, TurnModel.class);
			if (model == null || model.net == null || model.net.sizes.length < 2 || model.net.inputs() != FEATURES || model.net.outputs() != ANSWERS) {
				throw new IOException(file.getFileName() + " is not a model this version can use");
			}
			if (model.reaction == null) {
				model.reaction = new Latency();
			}
			if (model.chain == null) {
				model.chain = new Latency();
			}
			if (model.pace == null) {
				model.pace = new Pace();
			}
			if (model.report == null) {
				model.report = new ArrayList<>();
			}
			return model;
		} catch (JsonParseException e) {
			throw new IOException(file.getFileName() + " is not a model file: " + e.getMessage(), e);
		}
	}

	static double asinh(double value) {
		double size = Math.abs(value);
		return Math.signum(value) * Math.log(size + Math.sqrt(size * size + 1.0));
	}

	static double sigmoid(double value) {
		return value >= 0.0 ? 1.0 / (1.0 + Math.exp(-value)) : Math.exp(value) / (1.0 + Math.exp(value));
	}

	static double softplus(double value) {
		return value > 30.0 ? value : value < -30.0 ? Math.exp(value) : Math.log1p(Math.exp(value));
	}
}
