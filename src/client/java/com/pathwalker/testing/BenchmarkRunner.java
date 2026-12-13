package com.pathwalker.testing;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.PathWalkerConfig;
import com.pathwalker.navigation.NavigationController;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.Attributes;

/**
 * Runs lanes of the test course under different movement setups and controllers, in the real game. Every result comes from
 * observed game state, and time always covers the complete route: a route that didn't finish counts as a failure.
 */
public final class BenchmarkRunner {
	public enum Mode {
		PURSUIT("pursuit", false, false, false),
		V1("v1", true, true, false),
		V2("v2", true, false, false),
		EXPERT("expert", true, false, true);

		final String label;
		final boolean useMpc;
		final boolean legacy;
		final boolean expert;

		Mode(String label, boolean useMpc, boolean legacy, boolean expert) {
			this.label = label;
			this.useMpc = useMpc;
			this.legacy = legacy;
			this.expert = expert;
		}
	}

	public enum Setup {
		STANDARD("standard", 0, 0, 0.1),
		SPEED_2("speed2", 2, 0, 0.1),
		SPEED_8("speed8", 8, 0, 0.1),
		EXTREME("extreme", 0, 0, 0.5),
		JUMP_2("jump2", 0, 2, 0.1),
		JUMP_4("jump4", 0, 4, 0.1),
		JUMP_8("jump8", 0, 8, 0.1),
		COMBO("combo", 8, 4, 0.1),
		CHANGING("changing", 0, 0, 0.1);

		public final String label;
		final int speedLevel;
		final int jumpLevel;
		final double baseSpeed;

		Setup(String label, int speedLevel, int jumpLevel, double baseSpeed) {
			this.label = label;
			this.speedLevel = speedLevel;
			this.jumpLevel = jumpLevel;
			this.baseSpeed = baseSpeed;
		}
	}

	public record Result(
		String lane, String setup, String mode, boolean completed, int arrivalTicks, double travelled, double maxSpeed,
		int collisions, int missedJumps, int replans, int stops, double predictionError, double maxPredictionError,
		double longRangeError, double landingError, int landings, int corrections, int impulses, double endError,
		float healthLost, boolean died, double planMs, double mpcMs, int profileChanges, int reversals, double jitter,
		double peakTurn, int snaps, int keyChanges, int jumpChanges, int headHits, int spins, double waterSeconds, int peakNodes, String failure
	) {
		public double seconds() {
			return arrivalTicks / 20.0;
		}

		public double blocksPerSecond() {
			return arrivalTicks == 0 ? 0.0 : travelled / seconds();
		}

		public String toRow() {
			return String.format("%-9s %-8s %-7s %-4s %6.2fs avg %5.2f coll %2d miss %d repl %2d stop %d rev %3d jit %5.2f peak %4.0f snap %3d keys %3d jump %3d err %.4f land %.3f end %.2f hp -%.0f mpc %.1fms head %2d spin %d water %4.1fs plan %5.0fms nodes %6d%s",
				lane, setup, mode, completed ? "OK" : died ? "DIED" : "FAIL", seconds(), blocksPerSecond(), collisions, missedJumps, replans, stops, reversals, jitter, peakTurn, snaps, keyChanges, jumpChanges,
				predictionError, landingError, Double.isNaN(endError) ? -1.0 : endError, healthLost, mpcMs, headHits, spins, waterSeconds, planMs, peakNodes,
				failure.isEmpty() ? "" : "  [" + failure + "]");
		}

		String toCsv() {
			return String.format("%s,%s,%s,%b,%d,%.3f,%.3f,%.3f,%.3f,%d,%d,%d,%d,%.5f,%.4f,%.4f,%.4f,%d,%d,%d,%.3f,%.1f,%b,%.2f,%.2f,%d,%d,%.3f,%.1f,%d,%d,%d,%d,%d,%.2f,%d,\"%s\"",
				lane, setup, mode, completed, arrivalTicks, seconds(), blocksPerSecond(), maxSpeed, travelled, collisions, missedJumps, replans, stops,
				predictionError, maxPredictionError, longRangeError, landingError, landings, corrections, impulses, endError, healthLost, died, planMs, mpcMs, profileChanges,
				reversals, jitter, peakTurn, snaps, keyChanges, jumpChanges, headHits, spins, waterSeconds, peakNodes, failure.replace('"', '\''));
		}
	}

	private record Run(TestCourse.Lane lane, Setup setup, Mode mode) {}

	private enum Phase { IDLE, BUILDING, TELEPORTING, RUNNING }

	private static final int TIMEOUT_TICKS = 1000;
	private static final int LONG_TIMEOUT_TICKS = 6000;
	private static final int TELEPORT_TIMEOUT_TICKS = 300;
	private static final int SETTLE_TICKS = 10;
	private static final int RETELEPORT_TICKS = 40;
	/** The long lane takes minutes per run, so it runs on a few setups that span the speed range rather than all of them. */
	private static final Set<Setup> LONG_LANE_SETUPS = Set.of(Setup.STANDARD, Setup.SPEED_8, Setup.EXTREME, Setup.COMBO);

	private final Minecraft minecraft;
	private final NavigationController navigation;
	private final Deque<Run> queue = new ArrayDeque<>();
	private final List<Result> results = new ArrayList<>();
	private final PositionAudit audit = new PositionAudit();
	private final FrameRecorder frames = new FrameRecorder();
	private boolean recordingFrames;
	private Phase phase = Phase.IDLE;
	private List<Mode> modes = List.of();
	private List<Setup> setups = List.of(Setup.STANDARD);
	private List<String> laneFilter = List.of();
	private volatile List<TestCourse.Lane> builtLanes;
	private volatile boolean setupApplied;
	private Run current;
	private int waited;
	private int settled;
	private int changeStage;
	private float startHealth;
	private boolean savedUseMpc;
	private boolean savedExpert;
	private boolean finished;

	public BenchmarkRunner(Minecraft minecraft, NavigationController navigation) {
		this.minecraft = minecraft;
		this.navigation = navigation;
	}

	public boolean isRunning() {
		return phase != Phase.IDLE;
	}

	public boolean isFinished() {
		return finished;
	}

	public List<Result> results() {
		return List.copyOf(results);
	}

	public List<TestCourse.Lane> lanes() {
		return builtLanes == null ? List.of() : builtLanes;
	}

	public int remaining() {
		return queue.size();
	}

	public PositionAudit positionAudit() {
		return audit;
	}

	public FrameRecorder frameRecorder() {
		return frames;
	}

	public void recordFrames(boolean enabled) {
		recordingFrames = enabled;
	}

	/** Standard movement on the main lanes. */
	public String start(List<Mode> modes) {
		return start(modes, List.of(Setup.STANDARD), List.of());
	}

	/** Runs the named lanes under every setup, or all short lanes when the lane list is empty. Returns an error or null. */
	public String start(List<Mode> modes, List<Setup> setups, List<String> lanes) {
		IntegratedServer server = minecraft.getSingleplayerServer();
		if (server == null) {
			return "The benchmark builds blocks and teleports you, so it only runs in singleplayer";
		}
		if (minecraft.player == null || isRunning()) {
			return "A benchmark is already running";
		}
		this.modes = List.copyOf(modes);
		this.setups = List.copyOf(setups);
		this.laneFilter = List.copyOf(lanes);
		results.clear();
		queue.clear();
		finished = false;
		builtLanes = null;
		savedUseMpc = navigation.config().useMpc;
		savedExpert = navigation.config().expertMovement;
		phase = Phase.BUILDING;
		chat("Building test course...");
		server.execute(() -> builtLanes = TestCourse.build(server.overworld()));
		return null;
	}

	public void cancel() {
		if (isRunning()) {
			navigation.stop();
			applySetupNow(Setup.STANDARD);
			complete("Benchmark cancelled");
		}
	}

	public void tick() {
		switch (phase) {
			case IDLE -> {
			}
			case BUILDING -> {
				if (builtLanes != null) {
					queueRuns();
					next();
				}
			}
			case TELEPORTING -> tickTeleporting();
			case RUNNING -> tickRunning();
		}
	}

	private void queueRuns() {
		for (Mode mode : modes) {
			for (Setup setup : setups) {
				for (TestCourse.Lane lane : builtLanes) {
					boolean isLong = lane.name().equals(TestCourse.LONG_LANE);
					boolean wanted = laneFilter.isEmpty()
						? !isLong
						: laneFilter.contains(lane.name()) && (!isLong || LONG_LANE_SETUPS.contains(setup));
					// v1 predates the newer lane types, so the comparison uses the lanes it was built and tuned on.
					if (wanted && (mode != Mode.V1 || lane.original())) {
						queue.add(new Run(lane, setup, mode));
					}
				}
			}
		}
	}

	private void next() {
		current = queue.poll();
		if (current == null) {
			applySetupNow(Setup.STANDARD);
			writeResults();
			complete("Benchmark finished");
			return;
		}
		if (minecraft.getSingleplayerServer() == null || minecraft.player == null) {
			complete("Benchmark stopped: left the world");
			return;
		}
		teleportAndPrepare(current);
		waited = 0;
		settled = 0;
		changeStage = 0;
		phase = Phase.TELEPORTING;
	}

	private void teleportAndPrepare(Run run) {
		IntegratedServer server = minecraft.getSingleplayerServer();
		BlockPos start = run.lane().start();
		UUID id = minecraft.player.getUUID();
		setupApplied = false;
		server.execute(() -> {
			ServerPlayer player = server.getPlayerList().getPlayer(id);
			ServerLevel level = server.overworld();
			if (player != null) {
				applySetup(player, run.setup());
				player.setHealth(player.getMaxHealth());
				// Sprint jumping burns food and a hungry player can't sprint, so every run starts fed to keep lanes comparable.
				player.getFoodData().setFoodLevel(20);
				player.getFoodData().setSaturation(20.0F);
				player.teleportTo(level, start.getX() + 0.5, start.getY(), start.getZ() + 0.5, Set.of(), -90.0F, 12.0F, true);
				player.setDeltaMovement(0.0, 0.0, 0.0);
				player.resetFallDistance();
			}
			setupApplied = true;
		});
	}

	private void applySetupNow(Setup setup) {
		IntegratedServer server = minecraft.getSingleplayerServer();
		if (server == null || minecraft.player == null) {
			return;
		}
		UUID id = minecraft.player.getUUID();
		server.execute(() -> {
			ServerPlayer player = server.getPlayerList().getPlayer(id);
			if (player != null) {
				applySetup(player, setup);
			}
		});
	}

	/** Real effects and real attribute changes, applied on the server like any potion or command would be. */
	private static void applySetup(ServerPlayer player, Setup setup) {
		player.removeAllEffects();
		player.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(setup.baseSpeed);
		if (setup.speedLevel > 0) {
			player.addEffect(new MobEffectInstance(MobEffects.SPEED, -1, setup.speedLevel - 1, false, false));
		}
		if (setup.jumpLevel > 0) {
			player.addEffect(new MobEffectInstance(MobEffects.JUMP_BOOST, -1, setup.jumpLevel - 1, false, false));
		}
	}

	private void tickTeleporting() {
		LocalPlayer player = minecraft.player;
		if (player == null) {
			complete("Benchmark stopped: left the world");
			return;
		}
		if (player.isDeadOrDying()) {
			player.respawn();
			teleportAndPrepare(current);
			return;
		}
		BlockPos start = current.lane().start();
		BlockPos end = current.lane().end();
		boolean inPlace = setupApplied
			&& player.distanceToSqr(start.getX() + 0.5, start.getY(), start.getZ() + 0.5) < 1.0
			&& player.onGround()
			&& isLaneLoadedNearStart(player, start, end);
		settled = inPlace ? settled + 1 : 0;
		if (settled >= SETTLE_TICKS) {
			PathWalkerConfig config = navigation.config();
			config.useMpc = current.mode().useMpc;
			config.legacyController = current.mode().legacy;
			config.expertMovement = current.mode().expert;
			startHealth = player.getHealth();
			navigation.start(end, false);
			audit.start(player.getUUID(), player.position());
			navigation.movement().setAudit(audit);
			if (recordingFrames) {
				frames.start(current.lane().name() + "_" + current.setup().label + "_" + current.mode().label + "_" + minecraft.options.getCameraType().name().toLowerCase());
			}
			waited = 0;
			phase = Phase.RUNNING;
		} else if (++waited > TELEPORT_TIMEOUT_TICKS) {
			navigation.start(player.blockPosition(), false);
			navigation.stop();
			record(false, "Couldn't get to the start of the lane");
			next();
		} else if (waited % RETELEPORT_TICKS == 0 && !inPlace) {
			// A far teleport can land before the chunks arrive, and the player then falls. Going again once they've loaded fixes it.
			teleportAndPrepare(current);
		}
	}

	/** The long lane is meant to outrun loaded chunks, so only the opening stretch has to be ready. */
	private static boolean isLaneLoadedNearStart(LocalPlayer player, BlockPos start, BlockPos end) {
		int last = Math.min(end.getX(), start.getX() + 72);
		for (int x = start.getX(); x <= last; x += 8) {
			if (!player.level().getChunkSource().hasChunk(x >> 4, start.getZ() >> 4)) {
				return false;
			}
		}
		return true;
	}

	private void tickRunning() {
		applyMidRunChange();
		int limit = current.lane().name().equals(TestCourse.LONG_LANE) ? LONG_TIMEOUT_TICKS : TIMEOUT_TICKS;
		NavigationController.State state = navigation.state();
		if (state == NavigationController.State.ARRIVED) {
			record(true, "");
			next();
		} else if (state == NavigationController.State.FAILED || state == NavigationController.State.IDLE || state == NavigationController.State.PAUSED) {
			record(false, navigation.statusMessage());
			navigation.stop();
			next();
		} else if (++waited > limit) {
			record(false, "Timed out: " + navigation.statusMessage());
			navigation.stop();
			next();
		}
	}

	/** The "changing" setup switches speed and jump mid-route, the way a potion wearing off or being drunk would. */
	private void applyMidRunChange() {
		if (current.setup() != Setup.CHANGING || minecraft.player == null) {
			return;
		}
		double fraction = (minecraft.player.getX() - current.lane().start().getX()) / (double) (current.lane().end().getX() - current.lane().start().getX());
		if (changeStage == 0 && fraction > 0.25) {
			changeStage = 1;
			applySetupNow(Setup.COMBO);
		} else if (changeStage == 1 && fraction > 0.6) {
			changeStage = 2;
			applySetupNow(Setup.STANDARD);
		}
	}

	private void record(boolean completed, String failure) {
		audit.stop();
		navigation.movement().setAudit(null);
		PositionAudit.Summary auditSummary = audit.summarize();
		PathWalkerClient.LOGGER.info("[audit] {} {} {} {} 40-tick replay mean {}", current.lane().name(), current.setup().label, current.mode().label, auditSummary.toRow(),
			String.format("%.4f", navigation.movement().meanVeryLongRangeError()));
		if (recordingFrames) {
			PathWalkerClient.LOGGER.info("[frames] {}", frames.stop().toRow());
		}
		LocalPlayer player = minecraft.player;
		boolean died = player != null && player.isDeadOrDying();
		float healthLost = player == null ? 0.0F : Math.max(0.0F, startHealth - player.getHealth());
		var movement = navigation.movement();
		Result result = new Result(
			current.lane().name(), current.setup().label, current.mode().label, completed, navigation.arrivalTicks(), navigation.travelled(), navigation.maxSpeed(),
			navigation.collisions(), navigation.recovery().missedJumps(), navigation.replans(), navigation.stops(), movement.meanPredictionError(), movement.maxPredictionError(),
			movement.meanLongRangeError(), movement.meanLandingError(), movement.landingSamples(), movement.serverCorrections(), movement.impulses(), navigation.endError(),
			healthLost, died, navigation.planMillis(), movement.meanPlanMillis(), navigation.profileChanges(), movement.steeringReversals(), movement.cameraJitter(),
			movement.peakYawRate(), movement.cameraSnaps(), movement.keyTransitions(), movement.jumpTransitions(), movement.headHits(), movement.spins(),
			navigation.waterTicks() / 20.0, navigation.peakSearchNodes(), failure
		);
		results.add(result);
		PathWalkerClient.LOGGER.info("[bench] {}", result.toRow());
		chat(result.lane() + " [" + result.setup() + "/" + result.mode() + "]: " + (completed ? String.format("%.2fs, %.2f b/s", result.seconds(), result.blocksPerSecond()) : "FAILED"));
	}

	private void writeResults() {
		Path file = FabricLoader.getInstance().getGameDir().resolve("pathwalker-benchmark.csv");
		List<String> lines = new ArrayList<>();
		lines.add("lane,setup,mode,completed,ticks,seconds,avg_blocks_per_second,max_blocks_per_second,travelled,collisions,missed_jumps,replans,stops,prediction_error,max_prediction_error,ten_tick_error,landing_error,landings,server_corrections,impulses,end_error,health_lost,died,plan_ms,mpc_ms,profile_changes,steering_reversals,camera_jitter,peak_turn_deg_per_tick,camera_snaps,key_transitions,jump_transitions,head_hits,spins,water_seconds,peak_search_nodes,failure");
		for (Result result : results) {
			lines.add(result.toCsv());
		}
		try {
			Files.write(file, lines);
			chat("Results saved to " + file.getFileName());
		} catch (IOException e) {
			PathWalkerClient.LOGGER.warn("Could not save benchmark results", e);
		}
	}

	private void complete(String message) {
		PathWalkerConfig config = navigation.config();
		config.useMpc = savedUseMpc;
		config.expertMovement = savedExpert;
		config.legacyController = false;
		phase = Phase.IDLE;
		finished = true;
		chat(message);
	}

	private void chat(String message) {
		if (minecraft.player != null) {
			minecraft.player.sendSystemMessage(Component.literal(com.pathwalker.PathWalkerClient.TAG + message));
		}
	}
}
