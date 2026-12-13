package com.pathwalker.hand.model;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Trains the network that makes turns (TurnModel) from a folder of recorded sessions, tests it, and writes it next to
 * the recordings as model.json. Run it with gw.bat handTrain; it needs no game.
 *
 * The test is the point. The recorded turns are dealt into five parts. Five times over, a network is trained on four
 * parts and never shown the fifth; then, for each turn of that fifth, it is asked for turns to the same mark, they are
 * put through the same frames and mouse counts a recording goes through and measured by the same code. So every
 * recorded turn ends up compared with turns made by a network that never saw it: how long a turn takes at each size,
 * how fast it gets, how often it carries past, how long the hand rests before clicking, and how much all of that
 * varies. Last, a judge (a second, simple model) is trained to tell the real turns from the made ones; if it can do
 * little better than a coin, the network's turns pass for the person's. A network that had merely learned its lessons
 * by heart would not pass, since it is only ever tested on turns it wasn't taught.
 *
 * The model written at the end is trained on every turn, for as long as did best in the tests.
 *
 *   --pretend     train on a made-up hand whose habits are known (SyntheticHand), to check the method itself. Writes nothing.
 *   --quick       one training and a fifth of the turns tested, not five and all of them: a fifth of the time, a rougher verdict
 *   --epochs N    the most passes over the recordings (120)
 *   --smooth N    test the turns as they come out at smoothness N (TurnModel.plan: 0.5 is the hand as it is, 1 half
 *                 its untidiness, 2 a quarter), to see what the setting changes: the lines it marks are where it has
 *                 moved the turns away from the hand's, which is what it is for. Not a verdict on the model, and
 *                 writes nothing.
 *   --speed N     the same for turns N times as fast as the hand (1 is the hand's own). Both can be given together.
 */
public final class Train {
	private static final int HIDDEN = 64;
	private static final int BATCH = 256;
	/** The made-up hand's game draws a frame about this often. */
	private static final double FRAME_MS = 8.4;
	/** How many turns the network makes for each kept-back one. */
	private static final int EACH = 6;
	/** How many parts the turns are dealt into for the test. */
	private static final int PARTS = 5;

	private record Turn(Move move, Shape shape, TurnModel.Example example) {
	}

	private record Fit(Net net, int epochs, double loss) {
	}

	/** What became of the turns a model was asked for. */
	private static final class Tally {
		int drawn;
		int unusable;
		int helped;
		int again;
		final java.util.Map<String, Integer> whyNot = new java.util.TreeMap<>();
	}

	/** Every step of a set of turns, laid end to end: what the network is told, and what the hand then did. */
	private static final class Steps {
		final List<double[]> told = new ArrayList<>();
		final List<double[]> did = new ArrayList<>();
	}

	private Train() {
	}

	public static void main(String[] args) throws Exception {
		boolean pretend = false;
		boolean quick = false;
		int most = 120;
		double smooth = TurnModel.HANDS_OWN;
		double speed = 1.0;
		Path folder = Path.of("../run/config/pathwalker-hand/sessions");
		for (int i = 0; i < args.length; i++) {
			if (args[i].equals("--pretend")) {
				pretend = true;
			} else if (args[i].equals("--quick")) {
				quick = true;
			} else if (args[i].equals("--smooth") && i + 1 < args.length) {
				smooth = Double.parseDouble(args[++i]);
			} else if (args[i].equals("--speed") && i + 1 < args.length) {
				speed = Double.parseDouble(args[++i]);
			} else if (args[i].equals("--epochs") && i + 1 < args.length) {
				most = Integer.parseInt(args[++i]);
			} else {
				folder = Path.of(args[i]);
			}
		}
		long began = System.nanoTime();
		if (!(smooth > 0.0) || !(speed > 0.0)) {
			System.out.println("--smooth and --speed take a multiplier above nought. The hand as it is is smoothness 0.5 and speed 1, and the trainer offers 0.5 to 2 of each.");
			return;
		}
		// The turns as they come out at a setting other than the hand's own: a look, and nothing is written.
		boolean look = smooth != TurnModel.HANDS_OWN || speed != 1.0;
		List<Session> sessions = pretend ? List.of(pretend(new Random(20261202L))) : read(folder);
		if (sessions.isEmpty()) {
			System.out.println("No recordings in " + folder.toAbsolutePath().normalize());
			return;
		}
		double count = count(sessions);
		List<Turn> turns = new ArrayList<>();
		int recorded = 0;
		for (Session session : sessions) {
			for (Move move : session.moves) {
				recorded++;
				Shape shape = Shape.of(move);
				TurnModel.Example example = TurnModel.example(move, shape);
				if (example != null) {
					turns.add(new Turn(move, shape, example));
				}
			}
		}
		System.out.printf(Locale.ROOT, "%d turns in %d session%s, %d of them usable%s%n", recorded, sessions.size(), sessions.size() == 1 ? "" : "s", turns.size(),
			pretend ? " (a made-up hand)" : "");
		if (turns.size() < 40) {
			System.out.println("Too few to train on: record more sessions first.");
			return;
		}
		int[] part = parts(turns, new Random(7L));
		int trainings = quick ? 1 : PARTS;
		List<double[]> real = new ArrayList<>();
		List<double[]> made = new ArrayList<>();
		Tally tally = new Tally();
		Unevenness realFrames = new Unevenness();
		Unevenness madeFrames = new Unevenness();
		List<Double> passes = new ArrayList<>();
		List<Double> calms = new ArrayList<>();
		List<Double> lumps = new ArrayList<>();
		List<Double> evens = new ArrayList<>();
		for (int p = 0; p < trainings; p++) {
			List<Turn> learn = new ArrayList<>();
			List<Turn> held = new ArrayList<>();
			for (int i = 0; i < turns.size(); i++) {
				(part[i] == p ? held : learn).add(turns.get(i));
			}
			Fit trial = fit(examples(learn), examples(held), count, most, true);
			TurnModel tested = model(trial.net(), learn, count, sessions.size());
			List<double[]> gaps = gaps(learn);
			settle(tested, learn, count, gaps);
			draw(tested, held, count, gaps, new Random(5L + p), EACH, real, made, tally, madeFrames, smooth, speed);
			for (Turn turn : held) {
				realFrames.add(turn.move());
			}
			passes.add((double) trial.epochs());
			calms.add(tested.calm);
			lumps.add(tested.lumpMs);
			evens.add(tested.even);
			System.out.printf(Locale.ROOT, "  training %d of %d: %d turns learned from, %d kept back and tested; best after %d passes; steps drawn from %.0f%% of the network's spread, "
				+ "evened out by %.2f, movement arriving every %.1f ms%n", p + 1, trainings, learn.size(), held.size(), trial.epochs(), tested.calm * 100.0, tested.even, tested.lumpMs);
		}
		double calm = median(calms);
		List<String> report = new ArrayList<>();
		report.add(trainings > 1
			? String.format(Locale.ROOT, "All %d turns tested, each against turns made by a network that never saw it (%d trainings, a fifth kept back each time)", real.size(), trainings)
			: String.format(Locale.ROOT, "%d turns tested (a fifth), against turns made by a network that never saw them", real.size()));
		double lump = median(lumps);
		double even = median(evens);
		report.add(String.format(Locale.ROOT, "Each step is drawn from %.0f%% of the spread the network gives and evened out by %.2f; the movement reaches the game every %.1f ms or so", calm * 100.0, even, lump));
		if (look) {
			report.add(String.format(Locale.ROOT, "The model's turns at smoothness %.2fx, speed %.2fx (your own hand is smoothness 0.50x, speed 1.00x): lines in capitals are where the settings have moved them away from yours",
				smooth, speed));
		}
		boolean passed = compare(real, made, realFrames, madeFrames, tally, new Random(5L), report);
		System.out.println();
		for (String line : report) {
			System.out.println(line);
		}
		if (look) {
			System.out.println();
			System.out.printf(Locale.ROOT, "A look at smoothness %.2fx, speed %.2fx, not a verdict on the model: nothing written.%n", smooth, speed);
			return;
		}

		Fit whole = fit(examples(turns), List.of(), count, Math.max(5, (int) Math.round(median(passes))), false);
		TurnModel model = model(whole.net(), turns, count, sessions.size());
		model.calm = calm;
		model.lumpMs = lump;
		model.even = even;
		model.passed = passed;
		model.report = report;
		model.trained = Instant.now().toString();
		System.out.println();
		if (pretend) {
			System.out.println("A made-up hand: nothing written.");
		} else {
			Path file = folder.toAbsolutePath().normalize().getParent().resolve("model.json");
			model.write(file);
			System.out.printf(Locale.ROOT, "Wrote %s (%d KB), trained on all %d turns%n", file, Files.size(file) / 1024, turns.size());
		}
		System.out.printf(Locale.ROOT, "%.0f s%n", (System.nanoTime() - began) / 1.0E9);
		System.out.println(passed ? "MODEL PASSED" : "MODEL NOT THERE YET");
	}

	/**
	 * Deals the turns into five parts, each with its share of every size of turn: the turns are put in order of size and
	 * each five in a row are dealt one to a part, at random. (Not every fifth turn as recorded: a session has a rhythm
	 * to it, and every fifth turn could be all of one sort.)
	 */
	private static int[] parts(List<Turn> turns, Random random) {
		Integer[] order = new Integer[turns.size()];
		for (int i = 0; i < order.length; i++) {
			order[i] = i;
		}
		Arrays.sort(order, java.util.Comparator.comparingDouble(i -> turns.get(i).example().amplitude()));
		int[] part = new int[order.length];
		int[] deal = new int[PARTS];
		for (int from = 0; from < order.length; from += PARTS) {
			for (int k = 0; k < PARTS; k++) {
				deal[k] = k;
			}
			for (int k = PARTS - 1; k > 0; k--) {
				int j = random.nextInt(k + 1);
				int swap = deal[k];
				deal[k] = deal[j];
				deal[j] = swap;
			}
			for (int k = 0; k < PARTS && from + k < order.length; k++) {
				part[order[from + k]] = deal[k];
			}
		}
		return part;
	}

	private static List<Session> read(Path folder) throws IOException {
		List<Session> sessions = new ArrayList<>();
		if (!Files.isDirectory(folder)) {
			return sessions;
		}
		List<Path> files;
		try (Stream<Path> listed = Files.list(folder)) {
			files = listed.filter(file -> file.getFileName().toString().endsWith(".json")).sorted().toList();
		}
		for (Path file : files) {
			sessions.add(Session.read(file));
		}
		return sessions;
	}

	/** What one mouse count turned the view, across the sessions: they should all be the same, and the middle one is taken. */
	private static double count(List<Session> sessions) {
		List<Double> counts = new ArrayList<>();
		for (Session session : sessions) {
			if (session.degreesPerCount > 0.0) {
				counts.add(session.degreesPerCount);
			}
		}
		return counts.isEmpty() ? 0.075 : median(counts);
	}

	/** How the frames of these recorded turns were spaced, for seeing made turns through frames spaced the same (Game.recorded). */
	private static List<double[]> gaps(List<Turn> turns) {
		List<Move> moves = new ArrayList<>();
		for (Turn turn : turns) {
			moves.add(turn.move());
		}
		return Game.gaps(moves);
	}

	private static List<TurnModel.Example> examples(List<Turn> turns) {
		List<TurnModel.Example> examples = new ArrayList<>();
		for (Turn turn : turns) {
			examples.add(turn.example());
		}
		return examples;
	}

	// ---- Training ----

	private static Fit fit(List<TurnModel.Example> learn, List<TurnModel.Example> held, double count, int most, boolean watch) {
		Random random = new Random(1L);
		// Each turn once as it was and once a little bigger or smaller: a turn of 40 degrees is near enough what one of
		// 37 or 43 would have been, and it keeps the network from learning the exact sizes it was shown.
		List<TurnModel.Example> widened = new ArrayList<>(learn);
		for (TurnModel.Example example : learn) {
			widened.add(scaled(example, 0.88 + random.nextDouble() * 0.22));
		}
		Steps steps = steps(widened, count);
		Steps check = steps(held, count);
		int n = steps.told.size();
		Net net = new Net(new int[] {TurnModel.FEATURES, HIDDEN, HIDDEN, TurnModel.ANSWERS}, random);
		int threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() - 1));
		Net.Work[] works = new Net.Work[threads];
		double[][] slopes = new double[threads][TurnModel.ANSWERS];
		for (int t = 0; t < threads; t++) {
			works[t] = net.work();
		}
		int[] order = new int[n];
		for (int i = 0; i < n; i++) {
			order[i] = i;
		}
		Net best = net.copy();
		double bestLoss = Double.MAX_VALUE;
		int bestEpoch = 0;
		for (int epoch = 1; epoch <= most; epoch++) {
			for (int i = n - 1; i > 0; i--) {
				int j = random.nextInt(i + 1);
				int swap = order[i];
				order[i] = order[j];
				order[j] = swap;
			}
			// The same for a given pass however many passes are run, so a second run of fewer passes ends where the first was then.
			double rate = Math.max(0.0002, 0.002 * Math.pow(0.97, epoch - 1));
			for (int from = 0; from < n; from += BATCH) {
				int first = from;
				int end = Math.min(n, from + BATCH);
				IntStream.range(0, threads).parallel().forEach(t -> {
					for (int i = first + t; i < end; i += threads) {
						double[] did = steps.did.get(order[i]);
						double[] answer = net.run(works[t], steps.told.get(order[i]));
						TurnModel.loss(answer, did[0], did[1], did[2] > 0.5, did[3] > 0.5, slopes[t]);
						net.blame(works[t], slopes[t]);
					}
				});
				net.learn(works, end - first, rate, 1.0E-5);
			}
			if (watch) {
				double loss = loss(net, check);
				if (loss < bestLoss - 1.0E-4) {
					best = net.copy();
					bestLoss = loss;
					bestEpoch = epoch;
				}
				if (epoch - bestEpoch >= 20) {
					break;
				}
			}
		}
		return watch ? new Fit(best, bestEpoch, bestLoss) : new Fit(net, most, Double.NaN);
	}

	private static double loss(Net net, Steps steps) {
		double[] slope = new double[TurnModel.ANSWERS];
		double total = 0.0;
		for (int i = 0; i < steps.told.size(); i++) {
			double[] did = steps.did.get(i);
			total += TurnModel.loss(net.run(steps.told.get(i)), did[0], did[1], did[2] > 0.5, did[3] > 0.5, slope);
		}
		return steps.told.isEmpty() ? 0.0 : total / steps.told.size();
	}

	private static TurnModel.Example scaled(TurnModel.Example example, double by) {
		TurnModel.Example out = new TurnModel.Example();
		out.goalYaw = example.goalYaw * by;
		out.goalPitch = example.goalPitch * by;
		out.radius = example.radius;
		out.chain = example.chain;
		out.latencyMs = example.latencyMs;
		out.x = example.x.clone();
		out.y = example.y.clone();
		for (int k = 0; k < out.x.length; k++) {
			out.x[k] *= by;
			out.y[k] *= by;
		}
		return out;
	}

	private static Steps steps(List<TurnModel.Example> examples, double count) {
		Steps steps = new Steps();
		for (TurnModel.Example example : examples) {
			TurnModel.State state = TurnModel.State.of(example, count);
			int last = example.x.length - 1;
			for (int k = 0; k < last; k++) {
				double[] told = new double[TurnModel.FEATURES];
				state.describe(told);
				double dx = example.x[k + 1] - example.x[k];
				double dy = example.y[k + 1] - example.y[k];
				boolean moved = Math.hypot(dx, dy) > TurnModel.MOVING * count;
				steps.told.add(told);
				steps.did.add(new double[] {TurnModel.asinh(dx / count), TurnModel.asinh(dy / count), moved ? 1.0 : 0.0, k == last - 1 ? 1.0 : 0.0});
				state.move(dx, dy);
			}
		}
		return steps;
	}

	private static TurnModel model(Net net, List<Turn> turns, double count, int sessions) {
		TurnModel model = new TurnModel();
		model.net = net;
		model.countDegrees = count;
		model.turns = turns.size();
		model.sessions = sessions;
		double fastest = 0.0;
		List<double[]> reaction = new ArrayList<>();
		List<double[]> chain = new ArrayList<>();
		for (Turn turn : turns) {
			TurnModel.Example example = turn.example();
			for (int k = 1; k < example.x.length; k++) {
				fastest = Math.max(fastest, Math.hypot(example.x[k] - example.x[k - 1], example.y[k] - example.y[k - 1]));
			}
			(example.chain ? chain : reaction).add(new double[] {example.amplitude(), example.latencyMs});
		}
		model.fastestStep = 1.2 * fastest;
		model.pace = TurnModel.Pace.fit(examples(turns));
		model.reaction = TurnModel.Latency.fit(reaction, 100.0, 220.0);
		model.chain = TurnModel.Latency.fit(chain, 0.0, 100.0);
		return model;
	}

	/**
	 * Sets how widely each step is drawn from the network's answer (TurnModel.calm), and the model's fine grain (see
	 * grain). Steps drawn one by one wobble more than a hand does, and a turn that wobbles falls short of its mark more
	 * often. A few settings of calm are tried on the turns the network learned from (never the kept-back ones, which are
	 * for the test alone), each with the fine grain that goes with it, and the one a judge finds hardest to tell from
	 * those real turns is kept.
	 */
	private static void settle(TurnModel model, List<Turn> learn, double count, List<double[]> gaps) {
		List<double[]> real = new ArrayList<>();
		for (Turn turn : learn) {
			real.add(measure(turn.shape()));
		}
		double best = Double.MAX_VALUE;
		double bestCalm = 1.0;
		double bestLump = 0.5;
		double bestEven = 0.0;
		for (double calm : new double[] {1.0, 0.85, 0.7}) {
			model.calm = calm;
			grain(model, learn, count, gaps);
			List<double[]> made = new ArrayList<>();
			Tally tally = new Tally();
			draw(model, learn, count, gaps, new Random(21L), 2, null, made, tally, null, TurnModel.HANDS_OWN, 1.0);
			double[] judged = judge(real, made, new Random(11L));
			double score = 2.0 * Math.abs(judged[1] - 0.5) + 2.0 * (tally.helped + tally.unusable) / Math.max(1.0, tally.drawn);
			if (score < best - 1.0E-9) {
				best = score;
				bestCalm = calm;
				bestLump = model.lumpMs;
				bestEven = model.even;
			}
		}
		model.calm = bestCalm;
		model.lumpMs = bestLump;
		model.even = bestEven;
	}

	/**
	 * Sets the model's fine grain: how much its steps are evened out (TurnModel.even) and how far apart its movement
	 * arrives (TurnModel.lumpMs), so that from one frame to the next its turns are uneven the way these recorded turns
	 * are. Two things are matched (Unevenness): how far a fast frame is off its neighbours, and whether a short frame is
	 * followed by a long one. The first is mostly a matter of how lumpily the movement arrives, so for each amount of
	 * evening-out the lumpiness that gives it is found; the second then tells the amounts of evening-out apart, since
	 * what the network leaves in is a wobble that lasts a few frames, and what a mouse puts in changes sign every frame.
	 * Only the bigger turns are used; a small turn is over before it has a fast stretch to measure.
	 */
	private static void grain(TurnModel model, List<Turn> learn, double count, List<double[]> gaps) {
		List<Turn> big = new ArrayList<>();
		for (Turn turn : learn) {
			if (turn.example().amplitude() >= 30.0) {
				big.add(turn);
			}
		}
		List<Turn> some = new ArrayList<>();
		int every = Math.max(1, big.size() / 160);
		for (int i = 0; i < big.size(); i += every) {
			some.add(big.get(i));
		}
		Unevenness real = new Unevenness();
		for (Turn turn : some) {
			real.add(turn.move());
		}
		model.even = 0.0;
		model.lumpMs = 0.5;
		if (real.frames() < 200 || real.spread() <= 0.0) {
			return;
		}
		double best = Double.MAX_VALUE;
		double bestEven = 0.0;
		double bestLump = 0.5;
		for (double even : new double[] {0.0, 0.25, 0.5, 0.75, 1.0}) {
			model.even = even;
			double lump = lumpiness(model, some, count, gaps, real.spread());
			Unevenness made = unevenness(model, some, count, gaps, lump);
			double off = Math.abs(made.together() - real.together()) + Math.abs(made.spread() / real.spread() - 1.0);
			if (off < best - 1.0E-9) {
				best = off;
				bestEven = even;
				bestLump = lump;
			}
		}
		model.even = bestEven;
		model.lumpMs = bestLump;
	}

	/**
	 * How far apart the model's movement has to arrive for a fast frame of its turns to these marks to be this far off
	 * its neighbours: wider apart is more uneven, so it is found by halving the range it can lie in.
	 */
	private static double lumpiness(TurnModel model, List<Turn> turns, double count, List<double[]> gaps, double wanted) {
		double low = 0.25;
		double high = 4.0;
		if (unevenness(model, turns, count, gaps, low).spread() >= wanted) {
			return low;
		}
		if (unevenness(model, turns, count, gaps, high).spread() <= wanted) {
			return high;
		}
		for (int i = 0; i < 6; i++) {
			double middle = 0.5 * (low + high);
			if (unevenness(model, turns, count, gaps, middle).spread() < wanted) {
				low = middle;
			} else {
				high = middle;
			}
		}
		return 0.5 * (low + high);
	}

	/** How uneven the frames of the model's turns to these marks are, with its movement arriving this far apart (which it is left set to). */
	private static Unevenness unevenness(TurnModel model, List<Turn> turns, double count, List<double[]> gaps, double lumpMs) {
		model.lumpMs = lumpMs;
		Random random = new Random(31L);
		Unevenness made = new Unevenness();
		for (Turn turn : turns) {
			TurnModel.Example example = turn.example();
			String kind = example.chain ? "chain" : "reaction";
			made.add(SelfCheck.frames(model.plan(example.goalYaw, example.goalPitch, kind, example.radius, random), kind, example.goalYaw, example.goalPitch, random, Double.NaN, count,
				Game.recorded(gaps, -300.0, random)));
		}
		return made;
	}

	// ---- The test ----

	/**
	 * One turn, measured: size, chain or not, start to click, moving time, rest before the click, top speed, when it came,
	 * carried past by, bend, bursts, wait, how far off the middle the click landed, and its fine grain: how much the
	 * speed jumps about from one 8 ms to the next (as a share of the distance moved), and how many humps the speed has.
	 */
	private static double[] measure(Shape shape) {
		int every = (int) Math.round(TurnModel.STEP_MS / Shape.STEP_MS);
		int steps = Math.min((shape.yaw.length - 1) / every, (int) Math.ceil(shape.clickAtMs / TurnModel.STEP_MS));
		double[] speed = new double[Math.max(0, steps)];
		double top = 1.0E-9;
		double path = 1.0E-9;
		for (int k = 0; k < steps; k++) {
			speed[k] = Math.hypot(shape.yaw[(k + 1) * every] - shape.yaw[k * every], shape.pitch[(k + 1) * every] - shape.pitch[k * every]);
			top = Math.max(top, speed[k]);
			path += speed[k];
		}
		double ragged = 0.0;
		int humps = 0;
		for (int k = 1; k + 1 < steps; k++) {
			ragged += Math.abs(speed[k + 1] - 2.0 * speed[k] + speed[k - 1]);
			if (speed[k] > 0.15 * top && speed[k] >= speed[k - 1] && speed[k] > speed[k + 1]) {
				humps++;
			}
		}
		return new double[] {shape.amplitude, "chain".equals(shape.kind) ? 1.0 : 0.0, shape.clickAtMs, shape.moveMs, shape.clickDelayMs, shape.peakSpeed, shape.peakAt,
			shape.overshoot, Math.abs(shape.bend), shape.parts, shape.latencyMs, shape.clickError, ragged / path, humps};
	}

	/**
	 * Asks the model for turns to the same marks as these recorded turns, each of them this many times, and measures
	 * them: through the same frames and whole mouse counts as a recording, and by the same code.
	 */
	private static void draw(TurnModel model, List<Turn> turns, double count, List<double[]> gaps, Random random, int each, List<double[]> real, List<double[]> made, Tally tally,
		Unevenness frames, double smooth, double speed) {
		String[] why = new String[1];
		int helped = model.helped();
		int again = model.again();
		for (Turn turn : turns) {
			if (real != null) {
				real.add(measure(turn.shape()));
			}
			TurnModel.Example example = turn.example();
			String kind = example.chain ? "chain" : "reaction";
			for (int i = 0; i < each; i++) {
				Motion motion = model.plan(example.goalYaw, example.goalPitch, kind, example.radius, smooth, speed, random);
				Move move = SelfCheck.frames(motion, kind, example.goalYaw, example.goalPitch, random, Double.NaN, count, Game.recorded(gaps, -300.0, random));
				move.radius = example.radius;
				Shape shape = Shape.of(move, why);
				tally.drawn++;
				if (shape == null) {
					tally.unusable++;
					tally.whyNot.merge(why[0], 1, Integer::sum);
				} else {
					made.add(measure(shape));
					if (frames != null) {
						frames.add(move);
					}
				}
			}
		}
		tally.helped += model.helped() - helped;
		tally.again += model.again() - again;
	}

	private static boolean compare(List<double[]> real, List<double[]> made, Unevenness realFrames, Unevenness madeFrames, Tally tally, Random random, List<String> report) {
		boolean passed = true;
		report.add(String.format(Locale.ROOT, "%-44s %12s %12s", "", "yours", "the model"));
		String[] names = {"small turns (under 15 degrees)", "middling turns (15 to 60)", "big turns (over 60)"};
		double[] edges = {0.0, 15.0, 60.0, 1.0E9};
		for (int g = 0; g < 3; g++) {
			List<Double> realTime = new ArrayList<>();
			List<Double> madeTime = new ArrayList<>();
			List<Double> realSpeed = new ArrayList<>();
			List<Double> madeSpeed = new ArrayList<>();
			for (double[] row : real) {
				if (row[0] >= edges[g] && row[0] < edges[g + 1]) {
					realTime.add(row[2]);
					realSpeed.add(row[5]);
				}
			}
			for (double[] row : made) {
				if (row[0] >= edges[g] && row[0] < edges[g + 1]) {
					madeTime.add(row[2]);
					madeSpeed.add(row[5]);
				}
			}
			if (realTime.size() < 5 || madeTime.size() < 5) {
				report.add(String.format(Locale.ROOT, "%-44s %12s", names[g], "too few to compare (" + realTime.size() + ")"));
				continue;
			}
			passed &= line(report, names[g] + ": start to click, ms", median(realTime), median(madeTime), 0.20, 0.0, chance(madeTime, realTime.size(), Train::median, random));
			passed &= line(report, "    how much that varies (middle half), ms", spread(realTime), spread(madeTime), 0.50, 0.0, chance(madeTime, realTime.size(), Train::spread, random));
			passed &= line(report, "    top speed, degrees a second", median(realSpeed), median(madeSpeed), 0.25, 0.0, chance(madeSpeed, realSpeed.size(), Train::median, random));
		}
		passed &= line(report, "rest before the click, ms", median(column(real, 4)), median(column(made, 4)), 0.0, 40.0, null);
		passed &= line(report, "top speed comes this far through the turn", median(column(real, 6)), median(column(made, 6)), 0.0, 0.12, null);
		passed &= line(report, "share that carry past the mark", share(real, row -> row[7] > Math.max(0.5, 0.03 * row[0])), share(made, row -> row[7] > Math.max(0.5, 0.03 * row[0])), 0.0, 0.15, null);
		passed &= line(report, "share made in more than one burst", share(real, row -> row[9] > 1.5), share(made, row -> row[9] > 1.5), 0.0, 0.20, null);
		passed &= line(report, "bend off the straight line, share of turn", median(column(real, 8)), median(column(made, 8)), 0.0, 0.05, null);
		passed &= line(report, "click lands this far off the middle, degrees", median(column(real, 11)), median(column(made, 11)), 0.0, 0.35, null);
		// The fine grain: too smooth is as much a giveaway as too rough.
		passed &= line(report, "speed jumps from one 8 ms to the next, share", median(column(real, 12)), median(column(made, 12)), 0.20, 0.0, null);
		passed &= line(report, "humps in the speed of a turn", mean(column(real, 13)), mean(column(made, 13)), 0.25, 0.0, null);
		if (realFrames.frames() >= 200 && madeFrames.frames() >= 200) {
			passed &= line(report, "a fast frame is off its neighbours by, %", realFrames.spread() * 100.0, madeFrames.spread() * 100.0, 0.25, 1.5, null);
			passed &= line(report, "a short frame, then a long one (-1 always)", realFrames.together(), madeFrames.together(), 0.0, 0.15, null);
		}
		for (int chain = 0; chain <= 1; chain++) {
			int which = chain;
			List<Double> realWait = new ArrayList<>();
			List<Double> madeWait = new ArrayList<>();
			real.stream().filter(row -> row[1] == which).forEach(row -> realWait.add(row[10]));
			made.stream().filter(row -> row[1] == which).forEach(row -> madeWait.add(row[10]));
			if (realWait.size() >= 5 && madeWait.size() >= 5) {
				passed &= line(report, chain == 1 ? "wait before setting off, along a chain, ms" : "wait before setting off, new target, ms", median(realWait), median(madeWait), 0.0, 45.0, null);
			}
		}
		double helped = tally.helped / (double) Math.max(1, tally.drawn);
		boolean fewHelped = helped <= 0.05;
		boolean fewUnusable = tally.unusable <= 0.10 * tally.drawn;
		passed &= fewHelped && fewUnusable;
		report.add(String.format(Locale.ROOT, "%-44s %12s %11.0f%%   %s", "turns it couldn't finish by itself", "", helped * 100.0, fewHelped ? "ok" : "TOO MANY (5% allowed)"));
		report.add(String.format(Locale.ROOT, "%-44s %12s %11.0f%%   %s", "turns it made that can't be measured", "", tally.unusable * 100.0 / Math.max(1, tally.drawn),
			(fewUnusable ? "ok" : "TOO MANY (10% allowed)") + (tally.whyNot.isEmpty() ? "" : "  " + tally.whyNot)));
		report.add(String.format(Locale.ROOT, "%-44s %12s %11.0f%%", "turns that took it a second go at the mark", "", tally.again * 100.0 / Math.max(1, tally.drawn)));
		double[] judged = judge(real, made, new Random(11L));
		boolean fooled = judged[0] <= 0.65;
		passed &= fooled;
		report.add(String.format(Locale.ROOT, "A judge trained to tell your %d turns from %d of the model's is right %.0f%% of the time (50%% is a coin; 65%% or under passes)   %s",
			real.size(), made.size(), judged[0] * 100.0, fooled ? "ok" : "IT CAN TELL"));
		report.add(passed ? "Verdict: the model's turns pass for yours on every count." : "Verdict: not there yet. The lines marked in capitals are where it differs.");
		return passed;
	}

	/**
	 * One line of the comparison. Within the allowed share of your figure, or within the allowed amount, is ok. So is a
	 * figure of yours that lies where the model's own turns put it when only as many of them are taken as there are of
	 * yours (chance): a few dozen kept-back turns don't pin a middle figure down to a fifth, and a model that was exactly
	 * right would otherwise fail on the luck of which turns were kept back.
	 */
	private static boolean line(List<String> report, String what, double yours, double models, double share, double amount, double[] chance) {
		boolean near = Math.abs(models - yours) <= Math.max(amount, share * Math.abs(yours));
		boolean likely = chance != null && yours >= chance[0] && yours <= chance[1];
		report.add(String.format(Locale.ROOT, "%-44s %12.2f %12.2f   %s", what, yours, models,
			near ? "ok" : likely ? String.format(Locale.ROOT, "ok (as near as so few turns can tell: %.0f to %.0f)", chance[0], chance[1]) : "DIFFERS"));
		return near || likely;
	}

	/**
	 * Where a figure falls when it is worked out from only this many of the model's turns, picked at random, over and
	 * over: the range that holds all but the lowest and highest hundredth of the results.
	 */
	private static double[] chance(List<Double> made, int size, java.util.function.ToDoubleFunction<List<Double>> figure, Random random) {
		int times = 500;
		List<Double> results = new ArrayList<>();
		for (int t = 0; t < times; t++) {
			List<Double> some = new ArrayList<>();
			for (int i = 0; i < size; i++) {
				some.add(made.get(random.nextInt(made.size())));
			}
			results.add(figure.applyAsDouble(some));
		}
		return new double[] {at(results, 0.01), at(results, 0.99)};
	}

	private static List<Double> column(List<double[]> rows, int index) {
		List<Double> out = new ArrayList<>();
		for (double[] row : rows) {
			out.add(row[index]);
		}
		return out;
	}

	private static double share(List<double[]> rows, java.util.function.Predicate<double[]> which) {
		int count = 0;
		for (double[] row : rows) {
			if (which.test(row)) {
				count++;
			}
		}
		return rows.isEmpty() ? 0.0 : count / (double) rows.size();
	}

	private static double median(List<Double> values) {
		return at(values, 0.5);
	}

	private static double mean(List<Double> values) {
		double sum = 0.0;
		for (double value : values) {
			sum += value;
		}
		return values.isEmpty() ? 0.0 : sum / values.size();
	}

	/** The width of the middle half. */
	private static double spread(List<Double> values) {
		return at(values, 0.75) - at(values, 0.25);
	}

	private static double at(List<Double> values, double share) {
		if (values.isEmpty()) {
			return 0.0;
		}
		double[] sorted = new double[values.size()];
		for (int i = 0; i < sorted.length; i++) {
			sorted[i] = values.get(i);
		}
		Arrays.sort(sorted);
		double where = share * (sorted.length - 1);
		int low = (int) Math.floor(where);
		int high = Math.min(sorted.length - 1, low + 1);
		return sorted[low] + (sorted[high] - sorted[low]) * (where - low);
	}

	/**
	 * How often a judge can tell a real turn from one of the model's, on turns it wasn't trained on (the turns are split
	 * in five; it is trained on four parts and asked about the fifth, each part in turn). Half the time is a coin. The
	 * judge sees each turn's measurements (its fine grain among them: how much the speed jumps about, how many humps it
	 * has), their squares, and how they go with size, so it can catch a model whose turns are right on average but too
	 * alike, or too smooth, as well as one that is plainly off.
	 * Returns {how often it was right, with real and made counted equally; area under its curve}.
	 */
	private static double[] judge(List<double[]> real, List<double[]> made, Random random) {
		List<double[]> rows = new ArrayList<>();
		List<Integer> labels = new ArrayList<>();
		for (double[] row : real) {
			rows.add(seen(row));
			labels.add(1);
		}
		for (double[] row : made) {
			rows.add(seen(row));
			labels.add(0);
		}
		int n = rows.size();
		int width = rows.get(0).length;
		if (real.size() < 10 || made.size() < 10) {
			return new double[] {0.5, 0.5};
		}
		// Every measurement on the same footing: nought in the middle, one wide.
		for (int f = 0; f < width; f++) {
			double mean = 0.0;
			for (double[] row : rows) {
				mean += row[f] / n;
			}
			double square = 0.0;
			for (double[] row : rows) {
				square += (row[f] - mean) * (row[f] - mean) / n;
			}
			double wide = Math.sqrt(square) < 1.0E-9 ? 1.0 : Math.sqrt(square);
			for (double[] row : rows) {
				row[f] = (row[f] - mean) / wide;
			}
		}
		int[] part = new int[n];
		for (int i = 0; i < n; i++) {
			part[i] = random.nextInt(5);
		}
		double realWeight = made.size() / (double) real.size();
		double[] score = new double[n];
		for (int fold = 0; fold < 5; fold++) {
			double[] weights = new double[width + 1];
			for (int pass = 0; pass < 400; pass++) {
				double[] change = new double[width + 1];
				double total = 0.0;
				for (int i = 0; i < n; i++) {
					if (part[i] == fold) {
						continue;
					}
					double weight = labels.get(i) == 1 ? realWeight : 1.0;
					double off = (TurnModel.sigmoid(dot(weights, rows.get(i))) - labels.get(i)) * weight;
					double[] row = rows.get(i);
					for (int f = 0; f < width; f++) {
						change[f] += off * row[f];
					}
					change[width] += off;
					total += weight;
				}
				for (int f = 0; f <= width; f++) {
					weights[f] -= 0.3 * (change[f] / total + (f < width ? 0.01 * weights[f] : 0.0));
				}
			}
			for (int i = 0; i < n; i++) {
				if (part[i] == fold) {
					score[i] = dot(weights, rows.get(i));
				}
			}
		}
		double rightReal = 0.0;
		double rightMade = 0.0;
		double above = 0.0;
		for (int i = 0; i < n; i++) {
			if (labels.get(i) == 1) {
				rightReal += score[i] > 0.0 ? 1.0 : 0.0;
				for (int j = 0; j < n; j++) {
					if (labels.get(j) == 0) {
						above += score[i] > score[j] ? 1.0 : score[i] == score[j] ? 0.5 : 0.0;
					}
				}
			} else {
				rightMade += score[i] <= 0.0 ? 1.0 : 0.0;
			}
		}
		return new double[] {0.5 * (rightReal / real.size() + rightMade / made.size()), above / (real.size() * (double) made.size())};
	}

	private static double dot(double[] weights, double[] row) {
		double sum = weights[row.length];
		for (int f = 0; f < row.length; f++) {
			sum += weights[f] * row[f];
		}
		return sum;
	}

	/** What the judge is shown of a turn. (Not how far off the middle the click landed: that is measured a little differently for a recording, and has a line of its own.) */
	private static double[] seen(double[] row) {
		double size = Math.log(Math.max(0.3, row[0]));
		double time = Math.log(Math.max(8.0, row[2]));
		double moving = Math.log(Math.max(8.0, row[3]));
		double rest = Math.log1p(Math.max(0.0, row[4]));
		double speed = Math.log(Math.max(1.0, row[5]));
		double when = row[6];
		double past = Math.sqrt(Math.min(1.0, row[7] / Math.max(0.3, row[0])));
		double bend = Math.sqrt(Math.min(1.0, row[8]));
		double bursts = Math.min(4.0, row[9]);
		double ragged = Math.sqrt(Math.min(1.0, row[12]));
		double humps = Math.log1p(row[13]);
		return new double[] {size, row[1], time, moving, rest, speed, when, past, bend, bursts, time * time, moving * moving, rest * rest, speed * speed, when * when, past * past,
			bend * bend, time * size, speed * size, moving * size, rest * size, bursts * size, ragged, humps, ragged * ragged, humps * humps, ragged * size, humps * size};
	}

	// ---- A made-up hand, to check the method ----

	private static Session pretend(Random random) {
		Session session = new Session();
		session.synthetic = true;
		session.recorded = "a made-up hand";
		session.degreesPerCount = 0.0752;
		session.fps = 1000.0 / FRAME_MS;
		double[] radii = {1.0, 1.5, 2.5};
		for (int i = 0; i < 400; i++) {
			String kind = i % 2 == 0 ? "reaction" : "chain";
			double degrees = 2.0 * Math.pow(85.0, random.nextDouble());
			double way = random.nextDouble() * Math.PI * 2.0;
			double yaw = degrees * Math.cos(way);
			double pitch = Math.clamp(degrees * Math.sin(way) * 0.5, -80.0, 80.0);
			Move move = SelfCheck.frames(SyntheticHand.person(yaw, pitch, kind, random).motion(), kind, yaw, pitch, random, Double.NaN, session.degreesPerCount, FRAME_MS);
			move.radius = radii[random.nextInt(radii.length)];
			session.moves.add(move);
		}
		return session;
	}
}
