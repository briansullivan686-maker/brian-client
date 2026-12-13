package com.pathwalker;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;

/** User settings, stored in config/pathwalker.json. */
public final class PathWalkerConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** Predictive control. When off, the bot uses the simpler pure-pursuit follower. */
	public boolean useMpc = true;
	/** Damped camera, independent movement keys, strategy commitment and curved corners. Off gives the original v2 controller. */
	public boolean expertMovement = true;
	/** Start moving once the first stretch of a route is smoothed and checked, and optimise the rest a window at a time on the way. */
	public boolean progressiveOptimization = true;
	/**
	 * Keep to roads, walkways and floors where there are any, instead of the fastest line across whatever ground lies
	 * between: built surfaces are priced as quicker than they are and rough ground as slower, so a route follows the road
	 * unless leaving it saves a good deal.
	 */
	public boolean preferPaths = true;
	/**
	 * Walk down the middle of a passage, walkway or track instead of along its wall or edge: ground with a wall, a drop or
	 * the edge of the track close by is priced as slower, and the line is then moved to the middle of the room it has.
	 */
	public boolean keepToMiddle = true;
	/**
	 * Vary the routes walked, so the same trip isn't walked the same way, to the block, every time (navigation/RouteVariety):
	 * each trip, of the routes that cost about the same a different one may win, the line leans off the exact middle of a
	 * passage, and a long straight walk in the open bends a little. Only ever among routes that are safe to walk.
	 */
	public boolean varyRoutes = true;
	/** How much routes vary when varyRoutes is on: 0.5 to 2, where 1 is the usual amount. */
	public double routeVariety = 1.0;
	/**
	 * Travel by Aspect of the Void when one is in the hotbar: a trip is flown through the air as far as that goes, and
	 * only what is left is walked (see aotv/AotvTravel and NavigationController's flight).
	 */
	public boolean useAotv = true;
	/**
	 * While anything runs (a trip, a miner, Farming), your mouse is let go and your movement, click and hotbar keys are
	 * ignored, so you cannot knock it off by accident (movement/InputLock). The Stop key and each module's key still work.
	 */
	public boolean lockInput = true;
	/**
	 * How many times as fast as the player's own hand the view is turned, and so the clicks made, when travelling by
	 * Aspect of the Void: 0.5 to 2, where 1 is the hand's own speed (view/Hand). It is a setting of its own, apart from
	 * the speed for walking, which is the one in the hand's settings file: a trip through the air is falling all the
	 * while the hand is turning, so it wants a brisker hand than a walk does.
	 */
	public double aotvTurnSpeed = 4.0;
	/**
	 * How fast the view comes round when walking: 0.5 to 2, where 1 is the camera as it has always turned
	 * (movement/CameraController). 2 makes every walking turn in about half the time, 0.5 in about twice. The walker can
	 * only go where the view points, so a slower view takes corners wider. Not the hand model's speed: walking turns are
	 * not made by the hand model.
	 */
	public double walkTurnSpeed = 1.0;
	/**
	 * How fast the view comes round while a mining module walks (the Sand Miner), as walkTurnSpeed is for trips: times the
	 * usual, 0.5 to 2. Lower than walking by default: sand is swept in long easy curves, and a view that snaps round on
	 * them does not look like a hand.
	 */
	public double miningTurnSpeed = 0.6;
	/**
	 * Walk the way a person does, not the way that is quickest to the tick: keep off walls (wallDistance) and never hold the
	 * view dead still (viewDrift). On unless turned off; off, the line is the fastest one and the view a steady camera.
	 */
	public boolean humanWalking = true;
	/**
	 * H4: the shape of a view turn, walking and teleporting (CameraController.HUMAN, BEZIER, LINEAR). 0, human: walking,
	 * the eased camera; teleporting, the model of the player's own hand. 1, Bezier curves: eased in and out, teleporting
	 * along a slightly bowed curve. 2, linear: at one steady rate, straight to the mark.
	 */
	public int rotationStyle = 0;
	/** With humanWalking: how far the body keeps from a wall beside it where there is room, in blocks (0 to 1.5; 0 for none). */
	public double wallDistance = 1.0;
	/** With humanWalking: how far the view drifts about its heading while walking, in degrees (0 to 6; 0 for none). */
	public double viewDrift = 1.0;
	/**
	 * How far one click of the Aspect of the Void goes, in blocks, when it isn't to be read from the item: 0 reads it from
	 * the item in the hotbar (the SkyBlock one: 8, and one more for each Transmission Tuner on it; PathWalker's test item:
	 * 12). Every click is planned for this reach, so it has to be the item's own.
	 */
	public double aotvRangeBlocks = 0.0;
	public boolean allowParkour = true;
	public boolean allowSprintJumping = true;
	public boolean showPath = true;
	public com.pathwalker.gui.RouteVisualSettings visuals = new com.pathwalker.gui.RouteVisualSettings();
	public boolean showDebugOverlay = true;
	public boolean pauseOnManualInput = true;
	public int maxFallBlocks = 3;
	/** Base prediction horizon. It grows automatically with speed, up to 40 ticks. */
	public int horizonTicks = 16;
	public float maxTurnDegreesPerTick = 45.0F;
	/** How far in from a block's edge a landing should be, in blocks. */
	public double safetyMargin = 0.2;
	/** 0 is cautious, 1 is aggressive. Scales how much collisions and risky landings cost, and when braking is considered. */
	public double aggressiveness = 0.5;

	/** The Sand Miner's settings (mining/WalkSettings): loop sizes, view, area and the rest. */
	public com.pathwalker.mining.WalkSettings sand = new com.pathwalker.mining.WalkSettings();
	/** Farming (com.pathwalker.mining.Farmer): a step, a sweep across the crops ahead, the next step. */
	public com.pathwalker.mining.HarvestSettings farming = com.pathwalker.mining.Farmer.defaults();
	/** The Mithril Miner's settings (mining/MiningSettings): which blocks, turn speed, ping glide and the rest. */
	public com.pathwalker.mining.MiningSettings mithril = new com.pathwalker.mining.MiningSettings();
	/** Set while the Sand Miner walks: no sprint jumps on the straight, which would lift the shovel off the ground. Never saved. */
	public transient boolean noSprintJumpsNow = false;
	/** Times the usual cost of a step beside a hazard (a cactus) in a route search: raised while a module walks among many of them. Never saved. */
	public transient double hazardCostNow = 1.0;
	/** Set while a mining module walks (the Sand Miner): the view turns at the mining turn speed. Never saved. */
	public transient boolean miningNow = false;

	/** The turn speed the walker's view has now: the mining one while a mining module walks, the walking one on a trip. */
	public double walkTurn() {
		return miningNow ? miningTurnSpeed : walkTurnSpeed;
	}

	/** Benchmark only: reproduces the v1 controller under the same conditions, for fair comparison. Never saved. */
	public transient boolean legacyController = false;
	/** Test only: deliberately mis-scales the physics model so calibration can be measured. Never saved. */
	public transient float modelBias = 1.0F;

	/** Development aid: PATHWALKER_PREFER_PATHS=0 turns the path preference off whatever the setting, for comparing runs. */
	private static final boolean PATHS_FORCED_OFF = "0".equals(System.getenv("PATHWALKER_PREFER_PATHS"));

	public boolean keepsToPaths() {
		return preferPaths && !PATHS_FORCED_OFF;
	}

	/** Development aid: PATHWALKER_KEEP_MIDDLE=0 turns keeping to the middle off whatever the setting, for comparing runs. */
	private static final boolean MIDDLE_FORCED_OFF = "0".equals(System.getenv("PATHWALKER_KEEP_MIDDLE"));

	public boolean keepsToMiddle() {
		return keepToMiddle && !MIDDLE_FORCED_OFF;
	}

	private static Path file() {
		return FabricLoader.getInstance().getConfigDir().resolve("pathwalker.json");
	}

	public static PathWalkerConfig load() {
		Path file = file();
		if (Files.exists(file)) {
			try {
				String text = Files.readString(file);
				PathWalkerConfig config = GSON.fromJson(text, PathWalkerConfig.class);
				if (config != null) {
					keepOldSandSettings(text, config);
					if (config.visuals == null) config.visuals = new com.pathwalker.gui.RouteVisualSettings();
					config.visuals.normalize();
					return config;
				}
			} catch (IOException | RuntimeException e) {
				PathWalkerClient.LOGGER.warn("Could not read {}, using defaults", file, e);
			}
		}
		return new PathWalkerConfig();
	}

	/** Before 3.5.4 the Sand Miner's settings were kept one by one (sandLoopMin and the rest): read into sand once. */
	private static void keepOldSandSettings(String text, PathWalkerConfig config) {
		com.google.gson.JsonObject json = com.google.gson.JsonParser.parseString(text).getAsJsonObject();
		if (json.has("sand") || !json.has("sandLoopMin")) {
			return;
		}
		com.pathwalker.mining.WalkSettings sand = config.sand;
		sand.loopMin = json.has("sandLoopMin") ? json.get("sandLoopMin").getAsDouble() : sand.loopMin;
		sand.loopMax = json.has("sandLoopMax") ? json.get("sandLoopMax").getAsDouble() : sand.loopMax;
		sand.roam = json.has("sandRoam") ? json.get("sandRoam").getAsBoolean() : sand.roam;
		sand.viewWobble = json.has("sandViewWobble") ? json.get("sandViewWobble").getAsDouble() : sand.viewWobble;
		sand.pitch = json.has("sandPitch") ? json.get("sandPitch").getAsDouble() : sand.pitch;
		sand.reverse = json.has("sandReverse") ? json.get("sandReverse").getAsBoolean() : sand.reverse;
		sand.showMined = json.has("sandShowMined") ? json.get("sandShowMined").getAsBoolean() : sand.showMined;
		sand.showArea = json.has("sandShowArea") ? json.get("sandShowArea").getAsBoolean() : sand.showArea;
		sand.ahead = json.has("sandAhead") ? json.get("sandAhead").getAsDouble() : sand.ahead;
		sand.area = json.has("sandArea") ? json.get("sandArea").getAsInt() : sand.area;
	}

	public void save() {
		try {
			Files.createDirectories(file().getParent());
			visuals.normalize();
			Files.writeString(file(), GSON.toJson(this));
		} catch (IOException e) {
			PathWalkerClient.LOGGER.warn("Could not save PathWalker config", e);
		}
	}
}
