package com.pathwalker.view;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.hand.model.Beat;
import com.pathwalker.hand.model.Motion;
import com.pathwalker.hand.model.Settings;
import com.pathwalker.hand.model.TurnModel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * The hand on the mouse: the one place in PathWalker that turns the player's view.
 *
 * Every turn is made by the model trained on the player's own recorded mouse movement (handtrainer/, model/TurnModel):
 * a new movement each time, to a mark of a given size, with its own wait before it sets off, its own path and its own
 * moment for the click. Nothing here makes a movement of its own. The model is the one in config/pathwalker-hand
 * (model.json, written by the trainer's handTrain), or the one built into the jar when that was trained later or there
 * is none on file. With neither there is no hand: nothing is turned, and whoever asked is told why.
 *
 * A turn is planned from the view as it is to a mark (plan), begun (play), and from then on played once a drawn frame
 * (onFrame), read where the game's steady beat stood for that frame (model/Beat) and handed to the game through the
 * same call the mouse uses, exactly as the trainer's playback does. A turn is never changed once made: whoever asked
 * for it either lets it land or leaves it and begins a new one from wherever the view is by then. The click belongs to
 * whoever asked for the turn; they make it on the first game tick after the turn has reached its click (hasLanded),
 * with the view where the turn left it.
 *
 * How smooth the turns are is the player's choice, kept in settings.json beside the model: the same file the trainer's
 * /hand smooth and /hand speed write, so what is tuned there is what PathWalker does. How fast a turn is is given by
 * whoever asks for it, because the player has a speed for each use: the speed in that same file is the one for walking,
 * and travel by teleport has its own (PathWalkerConfig.aotvTurnSpeed).
 */
public final class Hand {
	/** The sizes of turn, in degrees, the model's own timing is measured at when it is read. */
	private static final double[] SIZES = {0.5, 1.0, 2.0, 4.0, 8.0, 15.0, 25.0, 40.0, 60.0, 90.0, 130.0, 180.0};
	private static final int MEASURED_TURNS = 24;
	private static final long SAY_AGAIN_NANOS = 10_000_000_000L;
	private static final double SHOWN_FRAMES = 1.75;

	/** A turn the model has made, from one view to a mark. It is played from the moment it is begun, and never changed. */
	public static final class Turn {
		private final Motion motion;
		private final double fromYaw;
		private final double fromPitch;
		private final double toYaw;
		private final double toPitch;
		private final double radius;
		private final String kind;
		private double begunMs = Double.NaN;
		private double playedMs = Double.NEGATIVE_INFINITY;

		private Turn(Motion motion, double fromYaw, double fromPitch, double toYaw, double toPitch, double radius, String kind) {
			this.motion = motion;
			this.fromYaw = fromYaw;
			this.fromPitch = fromPitch;
			this.toYaw = toYaw;
			this.toPitch = toPitch;
			this.radius = radius;
			this.kind = kind;
		}

		/** How long after it is begun the click comes, in milliseconds. */
		public double clickMs() {
			return motion.clickMs();
		}

		/** Where the view is this long after the turn is begun. */
		public float yawAt(double ms) {
			return (float) (fromYaw + motion.yawAt(ms));
		}

		public float pitchAt(double ms) {
			return (float) Math.clamp(fromPitch + motion.pitchAt(ms), -90.0, 90.0);
		}

		/** How long after it is begun the hand sets off. */
		public double startMs() {
			return motion.startMs();
		}

		/** Where the view is when the click comes: within the mark, off its middle by as much as this turn happened to end. */
		public float landYaw() {
			return (float) (fromYaw + motion.yawAt(motion.clickMs()));
		}

		public float landPitch() {
			return (float) Math.clamp(fromPitch + motion.pitchAt(motion.clickMs()), -90.0, 90.0);
		}

		/** How far from the middle of the mark the click lands, in degrees. */
		public double offMiddle() {
			return Math.hypot(landYaw() - toYaw, landPitch() - toPitch);
		}

		/** How far off the middle it was allowed to land. */
		public double radius() {
			return radius;
		}

		/** How far the view had to turn, in degrees. */
		public double size() {
			return Math.hypot(toYaw - fromYaw, toPitch - fromPitch);
		}

		/** "reaction" or "chain". */
		public String kind() {
			return kind;
		}

		/** The pitch the view started from: a turn begun steeply up or down is one the model has seen few of. */
		public double fromYaw() {
			return fromYaw;
		}

		public double fromPitch() {
			return fromPitch;
		}
	}

	private final Minecraft minecraft;
	/** One for good, never seeded again: no turn comes twice. */
	private final Random random = new Random();
	private final Beat beat = new Beat();
	private final long origin = System.nanoTime();
	private double beatMs;
	private double lastFrameMs = Double.NaN;
	/** The usual gap between two drawn frames, in milliseconds. */
	private double frameMs = 16.0;

	/**
	 * The game's ticks as they fall due. A frame runs the ticks that have fallen due since the frame before it, one after
	 * another, and is then drawn: one tick a frame or none, as a rule, but after the game has stood still (a test's
	 * warm-up, a long search) a whole run of them at once, ten at most, with no frame drawn between them. A turn begun on
	 * the first of such a run gets nowhere while the rest of the run goes by, and its click comes that many ticks later
	 * than the ticks' own times say. (Before each test leg the game stood still for six tenths of a second: the click
	 * was looked for on the 29th tick and came on the 40th.)
	 */
	private static final int MOST_TICKS_A_FRAME = 10;
	/** A gap between two drawn frames longer than a tick: the hand's movement arrives a tick or more at once. */
	private static final double SLOW_FRAME_MS = 50.0;
	private int framesDrawn;
	/** Since the count was last taken (takeFrames): the frames drawn, the gaps between them, and the ticks run after the first of a frame. */
	private int framesCounted;
	private double frameGaps;
	private int slowFrames;
	private double longestGap;
	private int burstTicks;
	private double frameResidual;
	private int tickFrame = -1;
	private int tickInFrame;
	private int ticksInFrame = 1;
	/** When the last tick of the frame now running fell due. */
	private double lastDueMs = Double.NaN;

	private TurnModel model;
	private String problem = "The hand model has not been looked for yet";
	private long modelStamp = Long.MIN_VALUE;
	private long modelSize = -1L;
	private Settings settings = new Settings();
	/** A setting has been changed here and not yet written to the file. */
	private boolean unkept;
	/** For one run only (PATHWALKER_HAND_SMOOTHNESS): never written to the settings file. */
	private final double smoothnessForRun = forRun("PATHWALKER_HAND_SMOOTHNESS");
	/** The model's own time to the click at each of SIZES, at its own speed: the 10th, 50th and 90th of a hundred. */
	private final double[][] measured = new double[3][SIZES.length];
	private double reactionMs;
	private long saidAt = Long.MIN_VALUE;

	private Turn playing;
	private int planned;
	private int played;

	public Hand(Minecraft minecraft) {
		this.minecraft = minecraft;
	}

	/** A setting given for one run in the environment, or 0 when none is. */
	public static double forRun(String name) {
		try {
			String value = System.getenv(name);
			return value == null || value.isBlank() ? 0.0 : Settings.kept(Double.parseDouble(value.trim()));
		} catch (NumberFormatException e) {
			return 0.0;
		}
	}

	public static Path folder() {
		return FabricLoader.getInstance().getConfigDir().resolve("pathwalker-hand");
	}

	public static Path modelFile() {
		return folder().resolve("model.json");
	}

	public static Path settingsFile() {
		return folder().resolve("settings.json");
	}

	/**
	 * Looks at the files again: the model when its file has changed since it was read (training again writes a new one),
	 * and the settings. Called when a trip begins, so nothing has to be restarted after training or tuning.
	 */
	public void refresh() {
		readSettings();
		TurnModel inMod = builtIn();
		Path file = modelFile();
		try {
			if (!Files.isRegularFile(file)) {
				modelStamp = Long.MIN_VALUE;
				if (inMod == null) {
					model = null;
					problem = "No trained hand model: none is built into this jar, and none is at " + file + " (the trainer's handTrain writes it): the view can't be turned";
				} else if (model != inMod) {
					use(inMod, "the one built into the mod");
				}
				return;
			}
			long stamp = Files.getLastModifiedTime(file).toMillis();
			long size = Files.size(file);
			if (model != null && stamp == modelStamp && size == modelSize) {
				return;
			}
			modelStamp = stamp;
			modelSize = size;
			TurnModel read = TurnModel.read(file);
			// Whichever was trained last: a model trained again is written to the file, and a newer jar brings a newer one of its own.
			if (inMod != null && trainedAt(inMod) > trainedAt(read)) {
				use(inMod, "the one built into the mod, trained after the one at " + file);
			} else {
				use(read, file.toString());
			}
		} catch (IOException | RuntimeException e) {
			if (inMod != null) {
				PathWalkerClient.LOGGER.warn("[hand] the model at {} can't be used ({}): the one built into the mod is used instead", file, e.getMessage());
				modelStamp = Long.MIN_VALUE;
				use(inMod, "the one built into the mod (the one at " + file + " can't be used)");
				return;
			}
			model = null;
			modelStamp = Long.MIN_VALUE;
			problem = "The hand model at " + file + " can't be used (" + e.getMessage() + "): the view can't be turned";
		}
	}

	/** Where the model built into the jar is (build.gradle puts the last trained one there). */
	private static final String BUILT_IN = "assets/pathwalker/hand/model.json";
	private TurnModel builtIn;
	private boolean builtInLooked;

	/** The model built into the jar, read once; null when this jar has none or it can't be used. */
	private TurnModel builtIn() {
		if (!builtInLooked) {
			builtInLooked = true;
			try {
				java.util.Optional<Path> inJar = FabricLoader.getInstance().getModContainer(PathWalkerClient.MOD_ID).flatMap(mod -> mod.findPath(BUILT_IN));
				if (inJar.isPresent()) {
					builtIn = TurnModel.read(inJar.get());
				}
			} catch (IOException | RuntimeException e) {
				PathWalkerClient.LOGGER.warn("[hand] the model built into the mod can't be used: {}", e.getMessage());
			}
		}
		return builtIn;
	}

	/** When a model was trained, in milliseconds; 0 when it doesn't say. */
	private static long trainedAt(TurnModel model) {
		try {
			return java.time.Instant.parse(model.trained).toEpochMilli();
		} catch (RuntimeException e) {
			return 0L;
		}
	}

	/** From now on turns are made by this model. */
	private void use(TurnModel read, String from) {
		measure(read);
		model = read;
		problem = null;
		PathWalkerClient.LOGGER.info("[hand] model read from {}: trained {} on {} turns of {} sessions, {}; smoothness {}{}, speed for walking {}", from, read.trained, read.turns, read.sessions,
			read.passed ? "passed its test" : "did NOT pass its test", String.format(Locale.ROOT, "%.2f", smoothness()), smoothnessForRun > 0.0 ? " (set for this run only)" : "",
			String.format(Locale.ROOT, "%.2f", speed()));
		StringBuilder times = new StringBuilder();
		for (int i = 0; i < SIZES.length; i++) {
			times.append(String.format(Locale.ROOT, "%s %.0f deg %.0f-%.0f-%.0f", i == 0 ? "" : ";", SIZES[i], measured[0][i], measured[1][i], measured[2][i]));
		}
		PathWalkerClient.LOGGER.info("[hand] its time to the click at its own speed, quick-usual-slow in ms:{}; a mark that has only just appeared, {} ms more", times, String.format(Locale.ROOT, "%.0f", reactionMs));
	}

	/**
	 * How long the model takes over turns of each size: asked of the model itself, by having it make some and reading
	 * when their clicks come. Whoever has to reckon with a turn that hasn't been made yet (how far will the player have
	 * fallen by the click after next) reckons with these, not with a formula of their own.
	 */
	private void measure(TurnModel model) {
		Random measuring = new Random();
		double[] clicks = new double[MEASURED_TURNS];
		for (int i = 0; i < SIZES.length; i++) {
			for (int k = 0; k < MEASURED_TURNS; k++) {
				// Sideways, slanting and up-and-down turns in turn, to either side.
				double way = (k % 3) * Math.PI / 4.0;
				double sign = k % 2 == 0 ? 1.0 : -1.0;
				clicks[k] = model.plan(sign * SIZES[i] * Math.cos(way), SIZES[i] * Math.sin(way), "chain", 1.5, TurnModel.HANDS_OWN, 1.0, measuring).clickMs();
			}
			Arrays.sort(clicks);
			measured[0][i] = clicks[MEASURED_TURNS / 10];
			measured[1][i] = clicks[MEASURED_TURNS / 2];
			measured[2][i] = clicks[MEASURED_TURNS * 9 / 10];
		}
		// And how much longer it takes when the mark has only just appeared, at a middling size of turn.
		double[] seen = new double[MEASURED_TURNS * 2];
		double[] unseen = new double[MEASURED_TURNS * 2];
		for (int k = 0; k < seen.length; k++) {
			double sign = k % 2 == 0 ? 1.0 : -1.0;
			seen[k] = model.plan(sign * 20.0, 5.0, "chain", 1.5, TurnModel.HANDS_OWN, 1.0, measuring).clickMs();
			unseen[k] = model.plan(sign * 20.0, 5.0, "reaction", 1.5, TurnModel.HANDS_OWN, 1.0, measuring).clickMs();
		}
		Arrays.sort(seen);
		Arrays.sort(unseen);
		reactionMs = Math.max(0.0, unseen[unseen.length / 2] - seen[seen.length / 2]);
	}

	/** Whether there is a model to turn the view with. */
	public boolean isReady() {
		return model != null;
	}

	/** Why there is no hand, or null when there is one. */
	public String problem() {
		return model != null ? null : problem;
	}

	/** Says in chat why the view can't be turned, at most every few seconds. */
	public void sayProblem() {
		LocalPlayer player = minecraft.player;
		long now = System.nanoTime();
		if (model != null || player == null || saidAt != Long.MIN_VALUE && now - saidAt < SAY_AGAIN_NANOS) {
			return;
		}
		saidAt = now;
		PathWalkerClient.LOGGER.warn("[hand] {}", problem);
		player.sendSystemMessage(Component.literal(com.pathwalker.PathWalkerClient.TAG + problem));
	}

	public double smoothness() {
		return smoothnessForRun > 0.0 ? smoothnessForRun : settings.smoothness;
	}

	/** The speed kept in the settings file, the one the trainer plays at: the speed of the hand when walking. */
	public double speed() {
		return settings.speed;
	}

	/** The smoothness as it is kept, for the slider: what a run was started with for itself is not shown there. */
	public double keptSmoothness() {
		return settings.smoothness;
	}

	/** Sets the smoothness, 0.5 to 2, from the next turn on. */
	public void smoothness(double times) {
		double kept = Settings.kept(times);
		unkept |= kept != settings.smoothness;
		settings.smoothness = kept;
	}

	/** Sets the speed, 0.5 to 2, from the next turn on. */
	public void speed(double times) {
		double kept = Settings.kept(times);
		unkept |= kept != settings.speed;
		settings.speed = kept;
	}

	/** Keeps the settings for next time, in the file the trainer reads too. Nothing is written when nothing was changed. */
	public void keep() {
		if (!unkept) {
			return;
		}
		try {
			settings.write(settingsFile());
			unkept = false;
		} catch (IOException e) {
			PathWalkerClient.LOGGER.warn("[hand] couldn't keep the settings: {}", e.getMessage());
		}
	}

	/**
	 * The settings on file, read afresh, so that what the trainer's /hand smooth and /hand speed wrote since is what
	 * counts here. A change made here that hasn't been kept yet is kept first, not read over.
	 */
	public void readSettings() {
		if (unkept) {
			keep();
			return;
		}
		settings = Settings.read(settingsFile());
	}

	/**
	 * The quickest a turn may be asked for: past the model's own most (Settings.MOST, 2) the model's quickest turn is
	 * played faster still, every moment of it sooner by the same share (Faster), so the path and where it lands are its own.
	 */
	public static final double MOST_SPEED = 4.0;

	/** How much faster than the model's own quickest a turn at this speed is played: 1 up to Settings.MOST. */
	private static double beyond(double speed) {
		return speed > Settings.MOST ? Math.min(speed, MOST_SPEED) / Settings.MOST : 1.0;
	}

	/** Every time a speed gives, model's and beyond together. */
	private static double times(double speed) {
		return Settings.kept(speed) * beyond(speed);
	}

	private double measuredAt(int which, double degrees, double speed) {
		double size = Math.clamp(degrees, SIZES[0], SIZES[SIZES.length - 1]);
		int above = 1;
		while (above < SIZES.length - 1 && SIZES[above] < size) {
			above++;
		}
		double share = (Math.log(size) - Math.log(SIZES[above - 1])) / (Math.log(SIZES[above]) - Math.log(SIZES[above - 1]));
		return (measured[which][above - 1] + share * (measured[which][above] - measured[which][above - 1])) / times(speed);
	}

	/** How long, in milliseconds, a turn of this many degrees usually takes the model from being asked for to its click, at this speed. */
	public double usualMs(double degrees, double speed) {
		return measuredAt(1, degrees, speed);
	}

	/** The same for one of its quicker turns of that size (one in ten is quicker). */
	public double quickMs(double degrees, double speed) {
		return measuredAt(0, degrees, speed);
	}

	/** The same for one of its slower turns (one in ten is slower). */
	public double slowMs(double degrees, double speed) {
		return measuredAt(2, degrees, speed);
	}

	/** How much longer the model usually takes over a turn to a mark that has only just appeared ("reaction") than to one already in sight, at this speed. */
	public double reactionMs(double speed) {
		return reactionMs / times(speed);
	}

	/** Game ticks in this many milliseconds, rounded up. */
	public static int ticksIn(double ms) {
		return (int) Math.ceil(ms / 50.0);
	}

	private double nowMs() {
		return (System.nanoTime() - origin) / 1.0E6;
	}

	/**
	 * A new turn from this view to a mark: its middle, and how far from the middle the click may land, in degrees. kind
	 * is "reaction" for a mark that has only just appeared and "chain" for one that was already in sight. Null when
	 * speed is how many times as fast as the player's own hand, 0.5 to 2: the setting of whoever is asking. Null when
	 * there is no model. Nothing moves until the turn is begun (play); a turn that is never begun is simply forgotten.
	 */
	public Turn plan(double viewYaw, double viewPitch, double markYaw, double markPitch, String kind, double radius, double speed) {
		if (model == null) {
			return null;
		}
		double yaw = Mth.wrapDegrees(markYaw - viewYaw);
		double pitch = Math.clamp(markPitch, -90.0, 90.0) - viewPitch;
		planned++;
		Motion motion = model.plan(yaw, pitch, kind, Math.max(0.0, radius), smoothness(), Settings.kept(speed), random);
		if (beyond(speed) > 1.0) {
			motion = new Faster(motion, beyond(speed));
		}
		int style = com.pathwalker.movement.CameraController.styleOf(PathWalkerClient.navigation().config().rotationStyle);
		if (style != com.pathwalker.movement.CameraController.HUMAN) {
			motion = new Shaped(motion, style == com.pathwalker.movement.CameraController.LINEAR, random);
		}
		return new Turn(motion, viewYaw, viewPitch, viewYaw + yaw, viewPitch + pitch, Math.max(0.0, radius), kind);
	}

	/**
	 * H4, PathWalkerConfig.rotationStyle: a turn of another shape than the hand's own. It starts, clicks and ends when the
	 * model's turn would have and lands where that would have landed, so everything that counts on the model's timing and
	 * aim holds as it is; only the way there differs. Linear: straight to the mark at one steady rate. Bezier: along a
	 * quadratic Bezier curve bowed a little to one side (another bow each turn), eased in and out.
	 */
	/** A turn played this many times as fast: the same path and landing, every moment of it sooner. */
	private record Faster(Motion of, double times) implements Motion {
		@Override
		public double yawAt(double ms) {
			return of.yawAt(ms * times);
		}

		@Override
		public double pitchAt(double ms) {
			return of.pitchAt(ms * times);
		}

		@Override
		public double startMs() {
			return of.startMs() / times;
		}

		@Override
		public double clickMs() {
			return of.clickMs() / times;
		}

		@Override
		public double endMs() {
			return of.endMs() / times;
		}
	}

	private static final class Shaped implements Motion {
		private static final double MOST_BOW = 0.06;
		private final double start, click, end, yaw, pitch, bowYaw, bowPitch;
		private final boolean linear;

		Shaped(Motion of, boolean linear, Random random) {
			this.linear = linear;
			start = of.startMs();
			click = of.clickMs();
			end = of.endMs();
			yaw = of.yawAt(click);
			pitch = of.pitchAt(click);
			double bow = linear ? 0.0 : (random.nextDouble() * 2.0 - 1.0) * MOST_BOW;
			bowYaw = -pitch * bow;
			bowPitch = yaw * bow;
		}

		private double share(double ms) {
			double t = Math.clamp((ms - start) / Math.max(1.0, click - start), 0.0, 1.0);
			return linear ? t : t * t * (3.0 - 2.0 * t);
		}

		@Override
		public double yawAt(double ms) {
			double s = share(ms);
			return yaw * s + bowYaw * 4.0 * s * (1.0 - s);
		}

		@Override
		public double pitchAt(double ms) {
			double s = share(ms);
			return pitch * s + bowPitch * 4.0 * s * (1.0 - s);
		}

		@Override
		public double startMs() {
			return start;
		}

		@Override
		public double clickMs() {
			return click;
		}

		@Override
		public double endMs() {
			return end;
		}
	}

	/**
	 * A quick flick of the view, as the player's own hand makes them while holding on a block it mines (measured from their
	 * recording, tools/mithril-test.ps1 -Demo): straight to the mark in the given time along a minimum-jerk path, bowed a
	 * little to one side, no wait before it and no aiming at the end. Played like any other turn.
	 */
	public Turn flick(double viewYaw, double viewPitch, double markYaw, double markPitch, double ms) {
		double yaw = Mth.wrapDegrees(markYaw - viewYaw);
		double pitch = Math.clamp(markPitch, -90.0, 90.0) - viewPitch;
		double length = Math.max(20.0, ms);
		double bow = (random.nextDouble() * 2.0 - 1.0) * 0.08;
		Motion motion = new Motion() {
			private double share(double at) {
				double t = Math.clamp(at / length, 0.0, 1.0);
				return t * t * t * (10.0 - 15.0 * t + 6.0 * t * t);
			}

			private double side(double at) {
				double t = Math.clamp(at / length, 0.0, 1.0);
				return 4.0 * t * (1.0 - t) * bow;
			}

			@Override
			public double yawAt(double at) {
				return yaw * share(at) - pitch * side(at);
			}

			@Override
			public double pitchAt(double at) {
				return pitch * share(at) + yaw * side(at);
			}

			@Override
			public double startMs() {
				return 0.0;
			}

			@Override
			public double clickMs() {
				return length;
			}

			@Override
			public double endMs() {
				return length;
			}
		};
		return new Turn(motion, viewYaw, viewPitch, viewYaw + yaw, viewPitch + pitch, 0.0, "flick");
	}

	/** Begins a turn: from the next frame the view moves along it. Whatever was being played is left where it has got to. */
	public void play(Turn turn) {
		turn.begunMs = beatMs;
		turn.playedMs = 0.0;
		playing = turn;
		played++;
	}

	/**
	 * Begins a turn from the moment the hand sets off, without the still moment before it (the reaction to a mark only
	 * just seen): for a mark that was known before the turn was asked for, as the next log is to a forager walking up to it
	 * (the user, 2026-12-13: "no delay after walker and then mining").
	 */
	public void playNow(Turn turn) {
		play(turn);
		double start = Math.max(0.0, turn.startMs());
		turn.begunMs = beatMs - start;
		turn.playedMs = start;
	}

	/** Lets go: nothing more is played, and the view stays where it is. */
	public void rest() {
		playing = null;
	}

	public Turn playing() {
		return playing;
	}

	/** Whether this turn is the one being played and has reached its click: the view is where it lands, and stays there. */
	public boolean hasLanded(Turn turn) {
		return turn != null && turn == playing && turn.playedMs >= turn.motion.clickMs();
	}

	/** Whether the view is being moved right now: a turn is being played and has not reached its click. */
	/** Whether the view is still being moved by a turn: before its click or after it, until the turn has played out. */
	public boolean isMoving() {
		return playing != null && playing.playedMs < playing.motion.endMs();
	}

	public boolean isTurning() {
		return playing != null && playing.playedMs < playing.motion.clickMs();
	}

	/**
	 * How many game ticks from the one now running the click of a turn begun this tick comes on: the first tick that
	 * starts after a frame has shown the turn at its click. Call from within a game tick.
	 */
	public int ticksToClick(Turn turn) {
		// The ticks this frame still runs after the one now running come at once, before the turn has moved; the ones
		// after them fall due every 50 ms from when the last of this frame's fell due.
		double due = Double.isNaN(lastDueMs) ? nowMs() - 50.0 * minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(true) : lastDueMs;
		int atOnce = Math.max(0, ticksInFrame - tickInFrame);
		// A frame is drawn up to a frame's gap before the tick that follows it, and reads the turn up to three quarters of
		// a gap before it is drawn (model/Beat): from this long after the click, the frame before a tick has shown it for sure.
		double shown = (Double.isNaN(turn.begunMs) ? beatMs : turn.begunMs) + turn.motion.clickMs() + SHOWN_FRAMES * frameMs;
		return atOnce + Math.max(1, (int) Math.ceil((shown - due) / 50.0));
	}

	/** Once at the start of every game tick, before anything asks when a click comes (ticksToClick). */
	public void onTick() {
		var clock = minecraft.getDeltaTracker();
		double residual = clock.getGameTimeDeltaPartialTick(true);
		if (tickFrame != framesDrawn) {
			// The first tick since a frame was drawn. The game has just counted the ticks this frame runs: those that fell
			// due since the frame before, whose share of a tick was left over then.
			tickFrame = framesDrawn;
			tickInFrame = 0;
			long count = Math.round(frameResidual + clock.getGameTimeDeltaTicks() - residual);
			ticksInFrame = (int) Math.max(1L, Math.min(MOST_TICKS_A_FRAME, count));
			lastDueMs = nowMs() - 50.0 * residual;
		} else if (tickInFrame >= ticksInFrame) {
			// More ticks than were counted, with no frame drawn here between them: counted from this one.
			ticksInFrame = tickInFrame + 1;
			lastDueMs = nowMs() - 50.0 * residual;
		}
		burstTicks += tickInFrame > 0 ? 1 : 0;
		tickInFrame++;
	}

	/**
	 * How the frames went since this was last asked, said in a line, and counted again from now. A test that runs beside
	 * others, or on a busy machine, draws its frames further apart; this is how that shows in its results and is not taken
	 * for something the pilot did.
	 */
	public String takeFrames() {
		String said = String.format("%d drawn, %.1f ms apart on average, %d more than %.0f ms apart, the longest %.0f ms; %d ticks run straight after another in the same frame",
			framesCounted, framesCounted == 0 ? 0.0 : frameGaps / framesCounted, slowFrames, SLOW_FRAME_MS, longestGap, burstTicks);
		framesCounted = 0;
		frameGaps = 0.0;
		slowFrames = 0;
		longestGap = 0.0;
		burstTicks = 0;
		return said;
	}

	/** When the tick now running fell due, on System.nanoTime's clock: a tick of a run that comes at once fell due some time ago. */
	public long tickDueNanos() {
		double due = Double.isNaN(lastDueMs) ? nowMs() : lastDueMs - 50.0 * Math.max(0, ticksInFrame - tickInFrame);
		return origin + (long) (due * 1.0E6);
	}

	/** How many turns have been asked of the model, and how many of them were begun. */
	public int planned() {
		return planned;
	}

	public int played() {
		return played;
	}

	/** Once a drawn frame, after the mouse has been applied to the view. This is the only place the view is turned. */
	public void onFrame() {
		double drawn = nowMs();
		double before = beatMs;
		beatMs = beat.at(drawn);
		if (!Double.isNaN(lastFrameMs) && drawn - lastFrameMs > 0.0 && drawn - lastFrameMs < 100.0) {
			frameMs += 0.1 * (drawn - lastFrameMs - frameMs);
		}
		if (!Double.isNaN(lastFrameMs)) {
			double gap = drawn - lastFrameMs;
			framesCounted++;
			frameGaps += gap;
			slowFrames += gap > SLOW_FRAME_MS ? 1 : 0;
			longestGap = Math.max(longestGap, gap);
		}
		lastFrameMs = drawn;
		framesDrawn++;
		frameResidual = minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(true);
		Turn turn = playing;
		LocalPlayer player = minecraft.player;
		if (turn == null || player == null) {
			return;
		}
		if (minecraft.isPaused()) {
			// The game is standing still, and so is the hand: the turn goes on from here when the game does.
			turn.begunMs += beatMs - before;
			return;
		}
		// Read on the game's beat, as a hand's movement arrives, and not at the moment this frame is drawn.
		double ms = beatMs - turn.begunMs;
		if (turn.playedMs >= turn.motion.endMs()) {
			// Played out. The view is left alone from here.
			return;
		}
		turn.playedMs = ms;
		turnTo(player, turn.fromYaw + turn.motion.yawAt(ms), turn.fromPitch + turn.motion.pitchAt(ms));
	}

	/** Turns the view the way the mouse does: through the same call, by the difference, so the game treats it as a mouse movement. */
	private static void turnTo(LocalPlayer player, double yaw, double pitch) {
		ViewWatch.note("hand");
		player.turn((yaw - player.getYRot()) / 0.15, (Math.clamp(pitch, -90.0, 90.0) - player.getXRot()) / 0.15);
	}
}
