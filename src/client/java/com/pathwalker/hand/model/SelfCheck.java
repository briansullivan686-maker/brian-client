package com.pathwalker.hand.model;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Checks the analysis and the model without the game (.\gw.bat handCheck). A pretend hand whose timings are known makes
 * a few hundred turns; they are turned into frames the way the trainer sees a real mouse (about 240 frames a second,
 * the view moving in whole mouse counts); and then:
 *
 * - the analysis has to find when each turn started and how long it took, to within a couple of frames on average,
 *   including along a chain, where the turn before is still arriving just before its click;
 * - it has to tell the turns that carried past the mark from the ones that didn't;
 * - it has to set aside a turn made by a hand that was already moving when its target appeared;
 * - the profile built from them has to come out with the pretend hand's own figures;
 * - the model has to plan turns that end exactly where asked, mostly from recordings, in a believable time;
 * - a session and a profile have to survive being written to a file and read back.
 *
 * Exits 1 and says what failed if any of it doesn't hold.
 */
public final class SelfCheck {
	private static final double COUNT_DEGREES = 0.15;
	private static final List<String> failures = new ArrayList<>();

	private SelfCheck() {
	}

	public static void main(String[] args) throws Exception {
		Random random = new Random(20261202L);
		Session session = new Session();
		session.synthetic = true;
		session.recorded = "self-check";
		session.sensitivity = 0.5;
		session.degreesPerCount = COUNT_DEGREES;
		session.fov = 70;
		session.fps = 240.0;

		int made = 400;
		int usable = 0;
		double startOff = 0.0;
		double moveOff = 0.0;
		int carried = 0;
		int carriedFound = 0;
		int clean = 0;
		int cleanCalledCarried = 0;
		for (int i = 0; i < made; i++) {
			String kind = i % 2 == 0 ? "reaction" : "chain";
			double degrees = 2.0 * Math.pow(85.0, random.nextDouble());
			double way = random.nextDouble() * Math.PI * 2.0;
			double yaw = degrees * Math.cos(way);
			double pitch = Math.clamp(degrees * Math.sin(way) * 0.5, -80.0, 80.0);
			SyntheticHand.Made turn = SyntheticHand.person(yaw, pitch, kind, random);
			Move move = frames(turn.motion(), kind, yaw, pitch, random);
			session.moves.add(move);
			Shape shape = Shape.of(move);
			if (shape == null) {
				continue;
			}
			usable++;
			startOff += Math.abs(shape.latencyMs - turn.truth().startMs());
			moveOff += Math.abs(shape.moveMs - turn.truth().moveMs());
			boolean saysCarried = shape.overshoot > Math.max(0.5, 0.03 * shape.amplitude);
			if (turn.truth().carriedPast()) {
				carried++;
				if (saysCarried) {
					carriedFound++;
				}
			} else {
				clean++;
				if (saysCarried) {
					cleanCalledCarried++;
				}
			}
		}
		session.tracks.add(following(140.0, random));

		check(usable >= made * 0.95, "usable turns: %d of %d", usable, made);
		check(startOff / usable < 15.0, "start of a turn found to within %.1f ms on average (limit 15)", startOff / usable);
		check(moveOff / usable < 30.0, "length of a turn found to within %.1f ms on average (limit 30)", moveOff / usable);
		check(carried > 0 && carriedFound >= carried * 0.8, "turns that carried past, found: %d of %d", carriedFound, carried);
		check(cleanCalledCarried <= clean * 0.05, "clean turns called carried past: %d of %d", cleanCalledCarried, clean);

		// A real hand doesn't always wait still for the next target: it settles, re-centres, fidgets. A target that
		// appears while it is doing that gets a turn that isn't one from rest, and it has to be set aside, not measured
		// as a hand that reacted in no time at all. (Its own random numbers, so the checks after it see the same turns.)
		Random restless = new Random(7L);
		int moving = 40;
		int setAside = 0;
		for (int i = 0; i < moving; i++) {
			double degrees = 3.0 + restless.nextDouble() * 27.0;
			double way = restless.nextDouble() * Math.PI * 2.0;
			double yaw = degrees * Math.cos(way);
			double pitch = degrees * Math.sin(way) * 0.5;
			SyntheticHand.Made turn = SyntheticHand.person(yaw, pitch, "reaction", restless);
			if (Shape.of(frames(turn.motion(), "reaction", yaw, pitch, restless, 90.0 + restless.nextDouble() * 80.0)) == null) {
				setAside++;
			}
		}
		check(setAside >= moving * 0.95, "turns by a hand already moving when the target appeared, set aside: %d of %d", setAside, moving);

		HandProfile profile = HandProfile.build(List.of(session));
		for (String line : profile.describe()) {
			System.out.println("  " + line);
		}
		// A quarter of the bigger turns carry past and come back, which adds about 165 ms to those: about 40 ms on average.
		double expected = SyntheticHand.BASE_MS + SyntheticHand.PER_DOUBLING_MS * Math.log(1.0 + 45.0 / 8.0) / Math.log(2.0) + 40.0;
		check(Math.abs(profile.turnMs(45.0) - expected) < 50.0, "a 45 degree turn: %.0f ms from the fit, %.0f ms expected", profile.turnMs(45.0), expected);
		check(Math.abs(profile.reactionStart[1] - SyntheticHand.REACTION_MS) < 25.0, "start after a target appears: %.0f ms, %.0f expected", profile.reactionStart[1], SyntheticHand.REACTION_MS);
		check(Math.abs(profile.chainStart[1] - SyntheticHand.CHAIN_MS) < 25.0, "start along a chain: %.0f ms, %.0f expected", profile.chainStart[1], SyntheticHand.CHAIN_MS);
		check(Math.abs(profile.carriedPast - carried / (double) usable) < 0.05, "share that carried past: %.2f, %.2f really did", profile.carriedPast, carried / (double) usable);
		check(Math.abs(profile.followLagMs - 140.0) <= 20.0, "following lag: %.0f ms, 140 expected", profile.followLagMs);

		HandModel model = new HandModel(profile);
		double worstMiss = 0.0;
		int oddTimes = 0;
		int plans = 300;
		for (int i = 0; i < plans; i++) {
			double degrees = 2.0 * Math.pow(85.0, random.nextDouble());
			double way = random.nextDouble() * Math.PI * 2.0;
			double yaw = degrees * Math.cos(way);
			double pitch = Math.clamp(degrees * Math.sin(way) * 0.5, -80.0, 80.0);
			String kind = i % 2 == 0 ? "reaction" : "chain";
			Motion motion = model.plan(yaw, pitch, kind, random);
			double miss = Math.hypot(motion.yawAt(motion.clickMs()) - yaw, motion.pitchAt(motion.clickMs()) - pitch);
			if (!(miss <= 1.0E9)) {
				miss = Double.MAX_VALUE;
			}
			worstMiss = Math.max(worstMiss, miss);
			double took = motion.clickMs() - motion.startMs();
			double usual = profile.turnMs(Math.hypot(yaw, pitch)) + profile.clickDelay[1];
			if (!(motion.startMs() >= 0.0) || !(motion.endMs() >= motion.clickMs()) || took < usual * 0.4 || took > usual * 2.5) {
				oddTimes++;
			}
			if (Math.abs(motion.yawAt(0.0)) > 1.0E-9 || Math.abs(motion.pitchAt(0.0)) > 1.0E-9) {
				oddTimes++;
			}
		}
		check(worstMiss < 1.0E-6, "planned turns end where asked: worst miss %.2e degrees", worstMiss);
		check(oddTimes <= plans * 0.03, "planned turns with an odd start or length: %d of %d", oddTimes, plans);
		check(model.recorded() >= plans * 0.9, "planned turns played from a recording: %d of %d", model.recorded(), plans);

		Path folder = Files.createTempDirectory("hand-check");
		try {
			Path sessionFile = folder.resolve("session.json");
			session.write(sessionFile);
			Session back = Session.read(sessionFile);
			check(back.moves.size() == session.moves.size() && back.tracks.size() == 1 && back.moves.get(7).t.length == session.moves.get(7).t.length
				&& Math.abs(back.moves.get(7).clickMs - session.moves.get(7).clickMs) < 1.0E-9, "a session reads back as written (%d KB for %d turns)", Files.size(sessionFile) / 1024, made);
			Path profileFile = folder.resolve("profile.json");
			profile.write(profileFile);
			HandProfile again = HandProfile.read(profileFile);
			check(again.shapes.size() == profile.shapes.size() && Math.abs(again.turnPerDoublingMs - profile.turnPerDoublingMs) < 1.0E-9, "a profile reads back as written (%d KB for %d turns)",
				Files.size(profileFile) / 1024, profile.shapes.size());
		} finally {
			try (var files = Files.list(folder)) {
				for (Path file : files.toList()) {
					Files.deleteIfExists(file);
				}
			}
			Files.deleteIfExists(folder);
		}

		// The turn-making network's promises that don't depend on what it has learned: whatever the network inside it
		// says (this one has learned nothing, so its turns have to be finished for it), the click comes, at a moment
		// after the hand set off, somewhere within the tolerance asked for and nowhere else; with no tolerance, on the
		// aim to the nearest mouse count; and the view only ever moves by whole mouse counts.
		TurnModel untrained = new TurnModel();
		untrained.net = new Net(new int[] {TurnModel.FEATURES, 8, TurnModel.ANSWERS}, random);
		int landedOff = 0;
		int inexact = 0;
		int malformed = 0;
		int deadCentre = 0;
		double furthestOff = 0.0;
		int drawn = 600;
		for (int i = 0; i < drawn; i++) {
			double degrees = 0.5 * Math.pow(360.0, random.nextDouble());
			double way = random.nextDouble() * Math.PI * 2.0;
			double yaw = degrees * Math.cos(way);
			double pitch = Math.clamp(degrees * Math.sin(way) * 0.5, -80.0, 80.0);
			double tolerance = new double[] {0.0, 1.5, 5.0}[i % 3];
			Motion turn = untrained.plan(yaw, pitch, i % 2 == 0 ? "reaction" : "chain", tolerance, random);
			double off = Math.hypot(turn.yawAt(turn.clickMs()) - yaw, turn.pitchAt(turn.clickMs()) - pitch);
			if (!Double.isFinite(off) || !(turn.clickMs() > turn.startMs()) || turn.endMs() < turn.clickMs() || turn.clickMs() > 12000.0) {
				malformed++;
			} else if (tolerance == 0.0) {
				inexact += off > 0.75 * untrained.countDegrees ? 1 : 0;
			} else {
				landedOff += off > tolerance + 1.0E-6 ? 1 : 0;
				deadCentre += off < 1.0E-3 ? 1 : 0;
				furthestOff = Math.max(furthestOff, off / tolerance);
			}
		}
		check(malformed == 0, "the network's turns: every one of %d clicks, after it set off (%d didn't)", drawn, malformed);
		int fractions = 0;
		Motion counted = untrained.plan(47.0, -11.0, "reaction", 1.5, random);
		for (double ms = 0.0; ms <= counted.endMs(); ms += 3.7) {
			double yawCounts = counted.yawAt(ms) / untrained.countDegrees;
			double pitchCounts = counted.pitchAt(ms) / untrained.countDegrees;
			fractions += Math.abs(yawCounts - Math.rint(yawCounts)) > 1.0E-6 || Math.abs(pitchCounts - Math.rint(pitchCounts)) > 1.0E-6 ? 1 : 0;
		}
		check(fractions == 0, "the network's turns: the view moves in whole mouse counts (%d moments between counts)", fractions);
		check(landedOff == 0, "the network's turns: the click lands within the tolerance asked for (%d of %d outside it; the furthest was %.0f%% of the way out)", landedOff, drawn * 2 / 3,
			furthestOff * 100.0);
		check(deadCentre < drawn / 30, "the network's turns: and not dead on the middle (%d of %d were)", deadCentre, drawn * 2 / 3);
		check(inexact == 0, "the network's turns: with no tolerance the click is on the aim, to the nearest mouse count (%d of %d weren't)", inexact, drawn / 3);

		// Smoothness and speed are plain multipliers. At a smoothness of 0.5 a turn is the hand's own; at 1 it is half as
		// far off the straight line as that same turn, at 2 a quarter as far, and with no end of smoothness the view goes
		// straight to where it clicks and never comes back. Whatever the smoothness, the turn clicks at the same moment
		// in the same place. Speed changes when and nothing else: twice as fast, the turn sets off and clicks in half the
		// time, half as fast in twice the time, along the same path to the same place.
		int wandered = 0;
		int moved = 0;
		int mistimed = 0;
		int offPath = 0;
		double furthestAside = 0.0;
		double halved = 0.0;
		double quartered = 0.0;
		int compared = 0;
		for (int i = 0; i < 200; i++) {
			double way = random.nextDouble() * Math.PI * 2.0;
			double size = 3.0 + random.nextDouble() * 110.0;
			double yaw = size * Math.cos(way);
			double pitch = size * Math.sin(way) * 0.5;
			String kind = i % 2 == 0 ? "reaction" : "chain";
			long seed = 9000L + i;
			Motion rough = untrained.plan(yaw, pitch, kind, 1.5, TurnModel.HANDS_OWN, 1.0, new Random(seed));
			Motion half = untrained.plan(yaw, pitch, kind, 1.5, 1.0, 1.0, new Random(seed));
			Motion quarter = untrained.plan(yaw, pitch, kind, 1.5, 2.0, 1.0, new Random(seed));
			Motion tidy = untrained.plan(yaw, pitch, kind, 1.5, Double.POSITIVE_INFINITY, 1.0, new Random(seed));
			Motion fast = untrained.plan(yaw, pitch, kind, 1.5, TurnModel.HANDS_OWN, 2.0, new Random(seed));
			Motion slow = untrained.plan(yaw, pitch, kind, 1.5, TurnModel.HANDS_OWN, 0.5, new Random(seed));
			double endYaw = tidy.yawAt(tidy.clickMs());
			double endPitch = tidy.pitchAt(tidy.clickMs());
			double far = Math.hypot(endYaw, endPitch);
			for (Motion smoother : new Motion[] {rough, half, quarter}) {
				if (Math.abs(smoother.clickMs() - tidy.clickMs()) > 1.0E-6 || Math.hypot(smoother.yawAt(smoother.clickMs()) - endYaw, smoother.pitchAt(smoother.clickMs()) - endPitch) > 1.0E-6) {
					moved++;
					break;
				}
			}
			// The hand's own turn at its fastest, in degrees a millisecond: what can arrive in one lump of movement is all
			// that a faster or slower playing of it may differ by, moment for moment.
			double fastest = 0.0;
			for (double ms = rough.startMs(); ms <= rough.clickMs(); ms += 4.0) {
				fastest = Math.max(fastest, Math.hypot(rough.yawAt(ms + 8.0) - rough.yawAt(ms), rough.pitchAt(ms + 8.0) - rough.pitchAt(ms)) / 8.0);
			}
			double lump = 5.0 * untrained.lumpMs * fastest + 3.0 * untrained.countDegrees;
			for (Motion paced : new Motion[] {fast, slow}) {
				double times = paced == fast ? 0.5 : 2.0;
				if (Math.abs(paced.clickMs() - rough.clickMs() * times) > 1.0E-6 || Math.abs(paced.startMs() - rough.startMs() * times) > 1.0E-6
					|| Math.hypot(paced.yawAt(paced.clickMs()) - endYaw, paced.pitchAt(paced.clickMs()) - endPitch) > 1.0E-6) {
					mistimed++;
				}
				boolean off = false;
				for (double ms = 0.0; ms <= rough.clickMs(); ms += 4.0) {
					off |= Math.hypot(paced.yawAt(ms * times) - rough.yawAt(ms), paced.pitchAt(ms * times) - rough.pitchAt(ms)) > lump;
				}
				offPath += off ? 1 : 0;
			}
			double before = 0.0;
			double roughAside = 0.0;
			double halfAside = 0.0;
			double quarterAside = 0.0;
			boolean back = false;
			for (double ms = tidy.startMs(); ms <= tidy.clickMs(); ms += 4.0) {
				double along = (tidy.yawAt(ms) * endYaw + tidy.pitchAt(ms) * endPitch) / far;
				furthestAside = Math.max(furthestAside, Math.abs(tidy.yawAt(ms) * endPitch - tidy.pitchAt(ms) * endYaw) / far);
				// A whole mouse count either way is all the view can say, so that much is no wandering.
				back |= along < before - 1.5 * untrained.countDegrees || along > far + 1.5 * untrained.countDegrees;
				before = Math.max(before, along);
				roughAside = Math.max(roughAside, Math.abs(rough.yawAt(ms) * endPitch - rough.pitchAt(ms) * endYaw) / far);
				halfAside = Math.max(halfAside, Math.abs(half.yawAt(ms) * endPitch - half.pitchAt(ms) * endYaw) / far);
				quarterAside = Math.max(quarterAside, Math.abs(quarter.yawAt(ms) * endPitch - quarter.pitchAt(ms) * endYaw) / far);
			}
			wandered += back ? 1 : 0;
			if (roughAside > 1.0) {
				halved += halfAside / roughAside;
				quartered += quarterAside / roughAside;
				compared++;
			}
		}
		check(moved == 0, "smoothness: a turn clicks at the same moment in the same place, however smooth (%d of 200 didn't)", moved);
		check(wandered == 0 && furthestAside < 1.5 * untrained.countDegrees,
			"smoothness: with no end of it, the view goes straight to where it clicks and never comes back (%d of 200 wandered; furthest off the line %.2f degrees)", wandered, furthestAside);
		check(compared >= 20 && Math.abs(halved / compared - 0.5) < 0.1, "smoothness: at 1 a turn is %.2f as far off the straight line as the hand's own (which is 0.5), over %d turns (0.5 expected)",
			compared == 0 ? 0.0 : halved / compared, compared);
		check(compared >= 20 && Math.abs(quartered / compared - 0.25) < 0.1, "smoothness: at 2 a turn is %.2f as far off the straight line as the hand's own, over %d turns (0.25 expected)",
			compared == 0 ? 0.0 : quartered / compared, compared);
		check(mistimed == 0, "speed: at 2 a turn sets off and clicks in half the time, at 0.5 in twice the time, in the same place (%d of 400 didn't)", mistimed);
		check(offPath == 0, "speed: and at every moment between it is where the hand's own turn is at that point in its time (%d of 400 weren't)", offPath);
		Settings fresh = Settings.read(java.nio.file.Path.of("no-such-folder", "settings.json"));
		check(fresh.smoothness == 1.0 && fresh.speed == 1.0 && Settings.kept(5.0) == 2.0 && Settings.kept(0.1) == 0.5 && Settings.kept(Double.NaN) == 1.0 && Settings.kept(1.3) == 1.3
			&& Settings.LEAST == TurnModel.HANDS_OWN,
			"settings: smoothness and speed both begin at 1 and are kept between 0.5 and 2, and the least smoothness is the hand as it is");

		// The beat a game takes the mouse on has to be found from when its frames are drawn, late frames and all: a played
		// turn is read on it, and a late frame must carry no more of the turn than an on-time one.
		for (double frameMs : new double[] {8.33, 4.17, 16.67}) {
			Game game = Game.pretend(frameMs, 0.0, new Random(17L));
			Beat beat = new Beat();
			double worst = 0.0;
			double sum = 0.0;
			double latest = 0.0;
			int beats = 0;
			for (int frame = 0; frame < 6000; frame++) {
				double drawnAt = game.draw();
				double found = beat.at(drawnAt);
				if (frame >= 40) {
					worst = Math.max(worst, Math.abs(found - game.shows()));
					sum += Math.abs(found - game.shows());
					latest = Math.max(latest, drawnAt - game.shows());
					beats++;
				}
			}
			check(sum / beats < 0.08 && worst < 0.6 && latest > 0.8,
				"the beat of a game drawing a frame every %.2f ms is found to within %.2f ms on average and %.2f at worst, with frames drawn up to %.2f ms late (limits 0.08 and 0.6)", frameMs,
				sum / beats, worst, latest);
		}

		if (failures.isEmpty()) {
			System.out.println("SELF-CHECK OK");
		} else {
			System.out.println("SELF-CHECK FAILED: " + failures.size());
			for (String failure : failures) {
				System.out.println("  FAILED " + failure);
			}
			System.exit(1);
		}
	}

	/** A motion as the trainer would have recorded it: a frame about every 4.2 ms, the view in whole mouse counts, the click on a frame. */
	private static Move frames(Motion motion, String kind, double targetYaw, double targetPitch, Random random) {
		return frames(motion, kind, targetYaw, targetPitch, random, Double.NaN);
	}

	/**
	 * The same, with the hand already moving for some other reason when the target appears, and going on moving until
	 * movingUntil milliseconds after it. Not a number: the hand is still, as far as this turn goes.
	 */
	private static Move frames(Motion motion, String kind, double targetYaw, double targetPitch, Random random, double movingUntil) {
		return frames(motion, kind, targetYaw, targetPitch, random, movingUntil, COUNT_DEGREES, 4.17);
	}

	/** The same, seen through a mouse whose count turns the view countDegrees, by a made-up game drawing a frame about every frameMs. */
	static Move frames(Motion motion, String kind, double targetYaw, double targetPitch, Random random, double movingUntil, double countDegrees, double frameMs) {
		return frames(motion, kind, targetYaw, targetPitch, random, movingUntil, countDegrees, Game.pretend(frameMs, -300.0, random));
	}

	/** The same, by this game: its frames, from 300 ms before the target appears. */
	static Move frames(Motion motion, String kind, double targetYaw, double targetPitch, Random random, double movingUntil, double countDegrees, Game game) {
		boolean already = !Double.isNaN(movingUntil);
		List<double[]> rows = new ArrayList<>();
		double drawn = Double.NEGATIVE_INFINITY;
		double click = Double.NaN;
		double until = motion.clickMs() + 150.0;
		// Along a chain the turn before is still arriving, from some other direction, until a tenth of a second or so
		// before its click. The analysis must not take that for this turn setting off early.
		double beforeDegrees = already ? 10.0 + random.nextDouble() * 25.0 : "chain".equals(kind) ? 5.0 + random.nextDouble() * 35.0 : 0.0;
		double beforeWay = random.nextDouble() * Math.PI * 2.0;
		double beforeEnds = already ? movingUntil : -(60.0 + random.nextDouble() * 100.0);
		while (drawn <= until || Double.isNaN(click)) {
			// A frame is written down with the time it was drawn, and shows the movement up to a moment a little before.
			drawn = game.draw();
			double at = game.shows();
			double u = Math.clamp((at - beforeEnds + 250.0) / 250.0, 0.0, 1.0);
			double arriving = beforeDegrees * (u * u * u * (10.0 + u * (-15.0 + 6.0 * u)) - 1.0);
			double yaw = Math.round((motion.yawAt(at) + arriving * Math.cos(beforeWay)) / countDegrees) * countDegrees;
			double pitch = Math.round((motion.pitchAt(at) + arriving * Math.sin(beforeWay)) / countDegrees) * countDegrees;
			rows.add(new double[] {drawn, yaw, pitch});
			if (Double.isNaN(click) && at >= motion.clickMs()) {
				click = drawn;
			}
		}
		Move move = new Move();
		move.kind = kind;
		move.targetYaw = targetYaw;
		move.targetPitch = targetPitch;
		move.radius = 1.5;
		move.clickMs = click;
		move.t = new double[rows.size()];
		move.yaw = new double[rows.size()];
		move.pitch = new double[rows.size()];
		for (int i = 0; i < rows.size(); i++) {
			move.t[i] = rows.get(i)[0];
			move.yaw[i] = rows.get(i)[1];
			move.pitch[i] = rows.get(i)[2];
		}
		move.clickError = Math.hypot(Shape.read(move.t, move.yaw, click) - targetYaw, Shape.read(move.t, move.pitch, click) - targetPitch);
		move.t = Session.rounded(move.t, 0.01);
		move.yaw = Session.rounded(move.yaw, 0.001);
		move.pitch = Session.rounded(move.pitch, 0.001);
		return move;
	}

	/** Twenty seconds of a drifting, jumping target, with the view a fixed time behind it. */
	private static Track following(double lagMs, Random random) {
		int count = 4800;
		Track track = new Track();
		track.t = new double[count];
		track.yaw = new double[count];
		track.pitch = new double[count];
		track.targetYaw = new double[count];
		track.targetPitch = new double[count];
		double phase = random.nextDouble() * 6.0;
		for (int i = 0; i < count; i++) {
			double at = i * 4.17;
			track.t[i] = at;
			track.targetYaw[i] = targetAt(at, phase);
			track.targetPitch[i] = 5.0 * Math.sin(at / 900.0 + phase);
			track.yaw[i] = targetAt(at - lagMs, phase);
			track.pitch[i] = 5.0 * Math.sin((at - lagMs) / 900.0 + phase);
		}
		return track;
	}

	private static double targetAt(double ms, double phase) {
		return 25.0 * Math.sin(ms / 1100.0 + phase) + 10.0 * Math.sin(ms / 430.0 + 2.0 * phase) + (ms > 9000.0 ? 40.0 : 0.0);
	}

	private static void check(boolean holds, String what, Object... values) {
		String line = String.format(Locale.ROOT, what, values);
		System.out.println((holds ? "ok      " : "FAILED  ") + line);
		if (!holds) {
			failures.add(line);
		}
	}
}
