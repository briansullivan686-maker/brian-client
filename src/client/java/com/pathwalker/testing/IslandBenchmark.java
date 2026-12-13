package com.pathwalker.testing;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.pathwalker.PathWalkerClient;
import com.pathwalker.PathWalkerConfig;
import com.pathwalker.navigation.NavigationController;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.Attributes;

/**
 * Runs route suites in one of two separate modes. Generic mode builds PathWalker's own made-up terrain courses (TerrainCourse)
 * and runs benchmark-routes/generic-terrain-routes.json; those courses are not SkyBlock islands. Island mode treats the
 * current world as the real map of one island, refuses to run unless that map is marked verified in
 * benchmark-maps/&lt;island&gt;/map.json, and runs that island's routes from benchmark-routes/routes.json. Each route is checked
 * before it runs, so one the terrain doesn't allow is reported INVALID rather than as a navigation failure. Every result is
 * appended to the CSV as soon as it's known, and a later run on the same code and map skips routes already done.
 */
public final class IslandBenchmark {
	public enum Suite {
		QUICK(120), FOCUSED(300), REGRESSION(900), FULL(0);

		/** Real-time budget in seconds. Zero means no budget. Going over is reported, never used as a reason to skip. */
		public final int budgetSeconds;

		Suite(int budgetSeconds) {
			this.budgetSeconds = budgetSeconds;
		}
	}

	public record Route(
		String id, String island, String map, boolean relative, BlockPos start, BlockPos end, String category, String difficulty,
		List<String> profiles, int maxSeconds, float maxHealthLost, double maxDetour, List<String> tags
	) {
		boolean generic() {
			return map.startsWith("generic");
		}
	}

	public record Outcome(String route, String profile, String result, String reason, double seconds) {}

	private record Job(Route route, String profile) {}

	private enum Phase { IDLE, BUILDING, VALIDATING, TELEPORTING, RUNNING }

	public static final String STANDARD = "standard";
	public static final String ENHANCED = "enhanced";
	private static final String ISLAND_ROUTES = "routes.json";
	private static final String GENERIC_ROUTES = "generic-terrain-routes.json";
	private static final String ISLAND_RESULTS = "island-results.csv";
	private static final String GENERIC_RESULTS = "generic-terrain-results.csv";
	private static final String ISLAND_CYCLE = "island-regression-cycle.txt";
	private static final String GENERIC_CYCLE = "generic-regression-cycle.txt";
	private static final int QUICK_ROUTES = 3;
	private static final int TELEPORT_TIMEOUT_TICKS = 300;
	private static final int SETTLE_TICKS = 10;
	/** Chunks around the start, in each direction, to wait for before a run; capped by render distance. */
	private static final int SURROUNDINGS_CHUNKS = 6;
	private static final int SURROUNDINGS_WAIT_TICKS = 200;
	private static final int RETELEPORT_TICKS = 40;
	/** On the server a set-up is commands, which count towards its chat spam limit: not more often than this. */
	private static final int REMOTE_RETELEPORT_TICKS = 100;
	private static final int PLANNING_ALLOWANCE_TICKS = 200;
	private static final int SNAP_RANGE = 6;
	private static final int SURFACE_Y = Integer.MIN_VALUE;
	private static final int SURFACE_SEARCH_RADIUS = 12;
	private static final int MAX_ENDPOINT_CANDIDATES = 8;
	private static final int CHECK_NODES = 200_000;
	private static final int CHECK_MARGIN = 48;
	/** PATHWALKER_REALTIME_PLANNING keeps the planner's normal 12 ms budget during benchmarks, to measure real-time behaviour. */
	private static final boolean REALTIME_PLANNING = System.getenv("PATHWALKER_REALTIME_PLANNING") != null;
	/** Development aid: PATHWALKER_AOTV=1 puts an Aspect of the Void in the hotbar for every run, so trips are flown as far as they can be. */
	private static final boolean WITH_AOTV = "1".equals(System.getenv("PATHWALKER_AOTV"));
	/** PATHWALKER_PROGRESSIVE=0 smooths each route whole before setting off, as before progressive optimisation, for comparison. */
	private static final boolean PROGRESSIVE = !"0".equals(System.getenv("PATHWALKER_PROGRESSIVE"));
	private static final int BENCHMARK_WARM_UP_PLANS = 150;
	/**
	 * Route-search benchmark (PATHWALKER_SEARCH_BENCH=n): instead of walking a leg, its first route search is made n times from
	 * the start, on the game thread with nothing else going on, and each is written to search-results.csv: expansions, nodes
	 * held, time, and the route's sections, length, cost and how far its end is from the goal. Expansions and routes repeat
	 * exactly from search to search; the times show the spread.
	 */
	private static final int SEARCH_BENCH = searchBenchRepeats();
	private static final int CHALLENGE_CHECK_MARGIN = 200;
	private static final int CHALLENGE_CHECK_NODES = 3_000_000;
	private static final String HEADER = "time,suite,route,island,map,map_kind,category,difficulty,profile,code,result,reason,seconds,avg_speed,max_speed,"
		+ "travelled,direct,detour,collisions,head_hits,spins,snaps,stops,missed_jumps,recovery_events,replans,local_repairs,stalls,"
		+ "prediction_error,max_prediction_error,plan_ms,peak_search_nodes,health_lost,real_seconds,hazard_touches,"
		+ "start_wait_s,still_s,searches,expansions,search_ms,mpc_ms,optimise_ms,client_cpu_ms,process_cpu_ms,alloc_mb,heap_mb";

	private final Minecraft minecraft;
	private final NavigationController navigation;
	private final Deque<Job> queue = new ArrayDeque<>();
	private final List<Outcome> outcomes = new ArrayList<>();
	private Phase phase = Phase.IDLE;
	private Suite suite;
	private boolean genericMode;
	private Path resultsDir;
	private String codeHash;
	private Set<String> alreadyDone = Set.of();
	private volatile Map<String, BlockPos> origins;
	private volatile boolean built;
	private volatile boolean validated;
	private volatile String invalidReason;
	private volatile BlockPos resolvedStart;
	private volatile BlockPos resolvedEnd;
	private volatile boolean setupApplied;
	/** Running on the local SkyBlockLab server (RemoteLab): set-up by its admin commands, no integrated server. */
	private boolean remote;
	/** On the server: the set-up commands for this leg have been sent. */
	private boolean remoteSent;
	/** On the server: the start has been moved onto the ground the client sees (the singleplayer check, on loaded chunks). */
	private boolean remoteSnapped;
	private Job current;
	private int waited;
	private int settled;
	/** How many ticks on the ground the replay has stepped back because its start had nothing under it. */
	private int replayStepsBack;
	private static final int MAX_REPLAY_STEPS_BACK = 20;
	private float startHealth;
	private long jobStartNanos;
	/** CPU time and allocation as the trip set off, after the warm-up, for what the trip itself cost. */
	private long tripProcessCpuStart;
	private long tripClientCpuStart;
	private long tripAllocStart;
	private long suiteStartNanos;
	private boolean finished;
	private boolean savedUseMpc;
	private boolean savedExpert;
	private boolean savedProgressive;
	/** The player died on the current run. */
	private boolean died;
	private String summary = "";

	public IslandBenchmark(Minecraft minecraft, NavigationController navigation) {
		this.minecraft = minecraft;
		this.navigation = navigation;
	}

	public boolean isRunning() {
		return phase != Phase.IDLE;
	}

	public boolean isFinished() {
		return finished;
	}

	public List<Outcome> outcomes() {
		return List.copyOf(outcomes);
	}

	public String summary() {
		return summary;
	}

	/** Finds the project's benchmark folders: an explicit setting, or the nearest folder up from the game directory that has them. */
	public static Path findProjectDir() {
		String configured = System.getenv("PATHWALKER_PROJECT_DIR");
		if (configured != null && !configured.isBlank()) {
			return Path.of(configured);
		}
		Path dir = FabricLoader.getInstance().getGameDir().toAbsolutePath();
		for (int i = 0; i < 5 && dir != null; i++, dir = dir.getParent()) {
			if (Files.exists(dir.resolve("benchmark-routes").resolve("routes.json"))) {
				return dir;
			}
		}
		return null;
	}

	/**
	 * Starts a suite. With generic set, it builds PathWalker's own terrain courses and runs the generic routes. Without it, the
	 * current world is taken to be the verified real map of mapIsland, and only that island's routes run. Returns an error, or
	 * null once started.
	 */
	public String start(Suite suite, List<String> focus, boolean generic, String mapIsland, List<String> profileOverride) {
		IntegratedServer server = minecraft.getSingleplayerServer();
		remote = server == null && RemoteLab.connected(minecraft);
		if (server == null && !remote) {
			return "Route suites teleport the player, so they only run in singleplayer, or on the local SkyBlockLab server with PATHWALKER_REMOTE=1";
		}
		if (remote && (generic || !REALTIME_PLANNING)) {
			// A server never waits for the planner, so the deterministic mode (the game paused while it plans) can't run there.
			return generic ? "Generic courses are built into the world, so they only run in singleplayer" : "On a server the game can't wait for the planner: set PATHWALKER_REALTIME_PLANNING=1";
		}
		if (minecraft.player == null || isRunning()) {
			return "Already running";
		}
		Path project = findProjectDir();
		if (project == null) {
			return "Can't find benchmark-routes/routes.json. Set PATHWALKER_PROJECT_DIR to the project folder";
		}
		if (!generic) {
			String problem = verifiedMapProblem(project, mapIsland);
			if (problem != null) {
				return problem;
			}
		}
		String routeFile = generic ? GENERIC_ROUTES : ISLAND_ROUTES;
		// Development aid: PATHWALKER_ROUTES_FILE runs another file of island routes in place of routes.json, in the order it
		// lists them. tools/tour-island.ps1 writes one for a tour of an island's named places.
		String otherFile = System.getenv("PATHWALKER_ROUTES_FILE");
		Path routePath = !generic && otherFile != null && !otherFile.isBlank() ? Path.of(otherFile) : project.resolve("benchmark-routes").resolve(routeFile);
		List<Route> routes;
		try {
			routes = loadRoutes(routePath);
			if (!routePath.endsWith(Path.of("benchmark-routes", routeFile))) {
				routeFile = routePath.getFileName().toString();
				PathWalkerClient.LOGGER.info("[{}] routes from {}", generic ? "generic" : "island", routePath);
			}
		} catch (IOException | RuntimeException e) {
			return "Couldn't read " + routeFile + ": " + e.getMessage();
		}
		this.suite = suite;
		this.genericMode = generic;
		this.resultsDir = project.resolve("benchmark-results");
		this.codeHash = codeHash();
		List<Job> jobs = select(routes, suite, focus, generic, mapIsland, profileOverride);
		if (jobs.isEmpty()) {
			return "No routes match " + suite + (focus.isEmpty() ? "" : " " + focus);
		}
		// PATHWALKER_FRESH runs everything again even where results for this exact code and map already exist.
		alreadyDone = System.getenv("PATHWALKER_FRESH") != null ? Set.of() : readDone();
		queue.clear();
		outcomes.clear();
		int skipped = 0;
		for (Job job : jobs) {
			if (alreadyDone.contains(key(job))) {
				skipped++;
			} else {
				queue.add(job);
			}
		}
		finished = false;
		savedUseMpc = navigation.config().useMpc;
		savedExpert = navigation.config().expertMovement;
		savedProgressive = navigation.config().progressiveOptimization;
		suiteStartNanos = System.nanoTime();
		PathWalkerClient.LOGGER.info("[{}] {} suite: {} routes to run, {} already done on this code and map", logTag(), suite, queue.size(), skipped);
		chat(suite + ": " + queue.size() + " routes" + (skipped > 0 ? ", " + skipped + " already done" : ""));
		if (generic) {
			Set<String> islands = new LinkedHashSet<>();
			for (Job job : queue) {
				islands.add(job.route().island());
			}
			built = false;
			phase = Phase.BUILDING;
			server.execute(() -> {
				origins = TerrainCourse.build(server.overworld(), islands);
				built = true;
			});
		} else {
			// Test runs already did this as the world opened (PathWalkerClient); this is for a suite started by hand.
			if (!remote) {
				server.execute(() -> keepMapAsItIs(server));
			}
			origins = Map.of();
			built = true;
			phase = Phase.BUILDING;
		}
		return null;
	}

	/**
	 * Keeps a real map as it is on the server it was captured from: no fire spread, leaf decay, crop growth or mobs. Rule names
	 * changed across versions, so both spellings are tried and whichever this version doesn't know just fails harmlessly.
	 *
	 * Test runs do this as the world opens, before its first tick. Done only when the suite started, 100 ticks in, it came too
	 * late: Galatea's captured mangrove leaves aren't persistent, and in those 5 seconds at the normal random tick speed each
	 * one far from a log had some 8% chance to decay. One was the ledge of F015's gap jump, so a replay of that moment
	 * sometimes found nothing to stand on, and runs differed from one another wherever the routes crossed those trees.
	 */
	public static void keepMapAsItIs(net.minecraft.server.MinecraftServer server) {
		for (String command : new String[] {
			"difficulty peaceful", "gamerule randomTickSpeed 0", "gamerule random_tick_speed 0",
			"gamerule doFireTick false", "gamerule fire_spread_radius_around_player 0", "gamerule doMobSpawning false", "gamerule spawn_mobs false"
		}) {
			server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(), command);
		}
	}

	public void cancel() {
		if (isRunning()) {
			navigation.stop();
			complete("Route suite cancelled");
		}
	}

	private String logTag() {
		return genericMode ? "terrain" : "island";
	}

	/**
	 * Island routes only ever run on a real map someone has checked: present in benchmark-maps/&lt;island&gt;/ with a map.json
	 * that records where it came from and says "verified": true. Null when it's fine, otherwise the reason it isn't.
	 */
	static String verifiedMapProblem(Path project, String island) {
		if (island == null || island.isBlank()) {
			return "No island named";
		}
		Path manifest = project.resolve("benchmark-maps").resolve(island).resolve("map.json");
		if (!Files.exists(manifest)) {
			return "No map for " + island + ": benchmark-maps/" + island + "/map.json is missing";
		}
		try {
			JsonObject map = JsonParser.parseString(Files.readString(manifest, StandardCharsets.UTF_8)).getAsJsonObject();
			if (!map.has("verified") || !map.get("verified").getAsBoolean()) {
				return "The " + island + " map isn't marked verified in its map.json";
			}
			if (!map.has("source_url") || map.get("source_url").getAsString().isBlank()) {
				return "The " + island + " map.json doesn't record a source URL";
			}
		} catch (IOException | RuntimeException e) {
			return "Couldn't read " + manifest + ": " + e.getMessage();
		}
		return null;
	}

	/**
	 * QUICK: a few short Hub routes, standard profile. FOCUSED: every route on the focus islands or categories, both profiles.
	 * REGRESSION: one representative route per island, alternating the profile from one regression run to the next so both
	 * get covered over time. FULL: everything on both profiles, and only ever when asked for by name.
	 */
	List<Job> select(List<Route> routes, Suite suite, List<String> focus, boolean generic, String mapIsland, List<String> profileOverride) {
		List<Route> usable = new ArrayList<>();
		// PATHWALKER_ROUTES narrows any suite to the named route ids: the one-route debug mode.
		String only = System.getenv("PATHWALKER_ROUTES");
		Set<String> onlyIds = only == null || only.isBlank() ? Set.of() : Set.of(only.split(","));
		// A replay (PATHWALKER_REPLAY) runs the one leg it came from.
		if (Replay.active() != null) {
			onlyIds = Set.of(Replay.active().routeId);
		}
		for (Route route : routes) {
			boolean right = generic ? route.generic() : !route.generic() && route.island().equals(mapIsland);
			right &= onlyIds.isEmpty() || onlyIds.contains(route.id());
			if (right) {
				usable.add(route);
			}
		}
		List<Job> jobs = new ArrayList<>();
		switch (suite) {
			case QUICK -> {
				List<Route> chosen = usable.stream().filter(route -> route.tags().contains("quick") && matches(route, focus)).limit(QUICK_ROUTES).toList();
				if (chosen.isEmpty()) {
					chosen = usable.stream().filter(route -> route.tags().contains("quick")).limit(QUICK_ROUTES).toList();
				}
				for (Route route : chosen) {
					addJobs(jobs, route, profileOverride.isEmpty() ? List.of(STANDARD) : profileOverride);
				}
			}
			case FOCUSED -> {
				List<String> wanted = focus.isEmpty() && generic ? List.of("village_streets") : focus;
				for (Route route : usable) {
					if (matches(route, wanted)) {
						addJobs(jobs, route, profileOverride.isEmpty() ? route.profiles() : profileOverride);
					}
				}
			}
			case REGRESSION -> {
				int cycle = readCycle();
				Set<String> islands = new HashSet<>();
				int index = 0;
				for (Route route : usable) {
					if (route.tags().contains("representative") && islands.add(route.island())) {
						String profile = (cycle + index++) % 2 == 0 ? STANDARD : ENHANCED;
						addJobs(jobs, route, profileOverride.isEmpty() ? List.of(profile) : profileOverride);
					}
				}
			}
			case FULL -> {
				for (Route route : usable) {
					addJobs(jobs, route, profileOverride.isEmpty() ? route.profiles() : profileOverride);
				}
			}
		}
		return jobs;
	}

	private static boolean matches(Route route, List<String> focus) {
		return focus.isEmpty() || focus.contains(route.island()) || focus.contains(route.category()) || focus.contains(route.id());
	}

	private static void addJobs(List<Job> jobs, Route route, List<String> profiles) {
		for (String profile : profiles) {
			if (route.profiles().contains(profile)) {
				jobs.add(new Job(route, profile));
			}
		}
	}

	public void tick() {
		switch (phase) {
			case IDLE -> {
			}
			case BUILDING -> {
				if (built) {
					next();
				}
			}
			case VALIDATING -> {
				if (validated) {
					if (invalidReason != null) {
						record("INVALID", invalidReason, false);
						next();
					} else {
						teleport();
						phase = Phase.TELEPORTING;
					}
				}
			}
			case TELEPORTING -> tickTeleporting();
			case RUNNING -> tickRunning();
		}
	}

	private void next() {
		current = queue.poll();
		if (current == null) {
			finishSuite();
			return;
		}
		if (!remote && minecraft.getSingleplayerServer() == null || minecraft.player == null || remote && !RemoteLab.connected(minecraft)) {
			complete("Route suite stopped: left the world");
			return;
		}
		jobStartNanos = System.nanoTime();
		validated = false;
		invalidReason = null;
		waited = 0;
		settled = 0;
		// Reset here, with the rest of the per-run state, not when the run sets off: a route found INVALID is recorded before it
		// ever sets off, and would otherwise carry a death over from the run before it.
		died = false;
		phase = Phase.VALIDATING;
		Route route = current.route();
		BlockPos origin = route.relative() ? origins.getOrDefault(route.island(), BlockPos.ZERO) : BlockPos.ZERO;
		BlockPos start = origin.offset(route.start());
		BlockPos end = origin.offset(route.end());
		if (remote) {
			// The client sees only loaded chunks, so the walking connection can't be checked here: the places are standing spots
			// given by the user, and a leg that can't be walked fails as it would in play.
			resolvedStart = start;
			resolvedEnd = end;
			remoteSnapped = false;
			validated = true;
			PathWalkerClient.LOGGER.info("[{}] on the server: {} to {} used as given (no walking check)", logTag(), start.toShortString(), end.toShortString());
			return;
		}
		IntegratedServer server = minecraft.getSingleplayerServer();
		server.execute(() -> {
			ServerLevel level = server.overworld();
			List<BlockPos> starts = candidates(level, start);
			List<BlockPos> ends = candidates(level, end);
			BlockPos s = starts.isEmpty() ? null : starts.get(0);
			BlockPos e = ends.isEmpty() ? null : ends.get(0);
			if (starts.isEmpty()) {
				invalidReason = "Start " + start.getX() + ", " + start.getZ() + " has nowhere to stand within " + SURFACE_SEARCH_RADIUS + " blocks";
			} else if (ends.isEmpty()) {
				invalidReason = "Destination " + end.getX() + ", " + end.getZ() + " has nowhere to stand within " + SURFACE_SEARCH_RADIUS + " blocks";
			} else {
				// A column can hold a roof, a tree top, open ground and a cave floor. Use the first start that connects on foot to
				// any of the destination's heights, which picks the real ground rather than wherever happens to be highest.
				BlockPos matchedStart = null;
				BlockPos matchedEnd = null;
				// God Potion legs are judged on the potion's moves too: jumps up to 3, falls to 6, short gap jumps.
				boolean potion = current.profile().equals(ENHANCED) && POTION_CHECK;
				checkRanOut = false;
				for (BlockPos candidate : starts) {
					BlockPos reached = current.route().tags().contains("challenge")
						? walkingRouteReach(level, candidate, ends, CHALLENGE_CHECK_MARGIN, CHALLENGE_CHECK_NODES, potion)
						: walkingRouteReach(level, candidate, ends, CHECK_MARGIN, CHECK_NODES, potion);
					if (reached != null) {
						matchedStart = candidate;
						matchedEnd = reached;
						break;
					}
				}
				if (matchedStart == null) {
					invalidReason = "No walking connection between any standing spot at the start (" + starts.size() + " tried) and the destination"
						+ (potion ? ", with the potion's jumps" : "") + (checkRanOut ? " (the search stopped at its node limit, so there may be one)" : "");
				} else {
					s = matchedStart;
					e = matchedEnd;
				}
			}
			resolvedStart = s;
			resolvedEnd = e;
			validated = true;
		});
	}

	/** Whether something solid is right under a standing player's feet at a spot. */
	private static boolean floorUnder(LocalPlayer player, net.minecraft.world.phys.Vec3 spot) {
		double half = player.getDimensions(net.minecraft.world.entity.Pose.STANDING).width() / 2.0;
		net.minecraft.world.phys.AABB under = new net.minecraft.world.phys.AABB(spot.x - half, spot.y - 0.05, spot.z - half, spot.x + half, spot.y, spot.z + half);
		return !player.level().noCollision(player, under);
	}

	/** The replay asked for (PATHWALKER_REPLAY), if it is of the leg being run. */
	private Replay replaying() {
		Replay replay = Replay.active();
		return replay != null && current != null && replay.isFor(current.route().id()) ? replay : null;
	}

	private void teleport() {
		IntegratedServer server = minecraft.getSingleplayerServer();
		UUID id = minecraft.player.getUUID();
		BlockPos start = resolvedStart;
		Replay replay = replaying();
		boolean enhanced = current.profile().equals(ENHANCED);
		setupApplied = false;
		if (remote) {
			if (replay != null) {
				RemoteLab.setUp(minecraft, replay.position.x, replay.position.y, replay.position.z, replay.yaw, enhanced);
			} else {
				RemoteLab.setUp(minecraft, start.getX() + 0.5, start.getY(), start.getZ() + 0.5, -90.0F, enhanced);
			}
			remoteSent = true;
			return;
		}
		server.execute(() -> {
			ServerPlayer player = server.getPlayerList().getPlayer(id);
			if (player != null) {
				applyProfile(player, enhanced);
				if (WITH_AOTV) {
					VoidAspect.give(player);
				}
				player.setHealth(player.getMaxHealth());
				player.getFoodData().setFoodLevel(20);
				player.getFoodData().setSaturation(20.0F);
				if (replay != null) {
					player.teleportTo(server.overworld(), replay.position.x, replay.position.y, replay.position.z, Set.of(), replay.yaw, 12.0F, true);
				} else {
					player.teleportTo(server.overworld(), start.getX() + 0.5, start.getY(), start.getZ() + 0.5, Set.of(), -90.0F, 12.0F, true);
				}
				player.setDeltaMovement(0.0, 0.0, 0.0);
				player.resetFallDistance();
			}
			setupApplied = true;
		});
	}

	/**
	 * Profile A is plain movement. Profile B is Speed VIII and Jump Boost IV together, amplifiers 7 and 3: the movement a God
	 * Potion gives. The teleport test (AotvTest) gives the same.
	 */
	static void applyProfile(ServerPlayer player, boolean enhanced) {
		// An imported map may have been looked around in spectator mode, which would let the player fly through walls.
		player.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
		player.removeAllEffects();
		player.getAttribute(Attributes.MOVEMENT_SPEED).setBaseValue(0.1);
		if (enhanced) {
			player.addEffect(new MobEffectInstance(MobEffects.SPEED, -1, 7, false, false));
			player.addEffect(new MobEffectInstance(MobEffects.JUMP_BOOST, -1, 3, false, false));
		}
	}

	private void tickTeleporting() {
		LocalPlayer player = minecraft.player;
		if (player == null) {
			complete("Route suite stopped: left the world");
			return;
		}
		if (player.isDeadOrDying()) {
			player.respawn();
			teleport();
			return;
		}
		if (remote && remoteSent && !setupApplied) {
			// Set up once the server's answer shows: the potion's speed on the player (or none, for plain movement).
			boolean enhanced = current.profile().equals(ENHANCED);
			setupApplied = enhanced == player.hasEffect(MobEffects.SPEED);
		}
		Replay replay = replaying();
		BlockPos start = replay != null ? BlockPos.containing(replay.position) : resolvedStart;
		BlockPos end = resolvedEnd;
		net.minecraft.world.phys.Vec3 spot = replay != null ? replay.position : new net.minecraft.world.phys.Vec3(start.getX() + 0.5, start.getY(), start.getZ() + 0.5);
		// Only the start has to be loaded. A destination hundreds of blocks off may be beyond render distance, and the navigator
		// plans long trips in legs as the world arrives; waiting for it here meant long routes could never begin.
		boolean loaded = player.level().getChunkSource().hasChunk(start.getX() >> 4, start.getZ() >> 4);
		// The first plan can only see what has loaded, so starting while chunks were still arriving gave a different first route
		// from run to run. Waiting a little for the area around the start makes repeated runs plan from the same world.
		loaded &= surroundingsLoaded(player, start, end) || waited > SURROUNDINGS_WAIT_TICKS;
		if (remote && loaded && !remoteSnapped && replay == null) {
			// A place given by the user may sit a block or two off the ground (Lava Springs, 2026-12-12: the player dropped off
			// the spot, wasn't at it, and was sent back every 2 s until the server kicked the account for spamming commands).
			remoteSnapped = true;
			BlockPos ground = snapToStandable(player.level(), start);
			if (end != null && player.level().getChunkSource().hasChunk(end.getX() >> 4, end.getZ() >> 4)) {
				BlockPos endGround = snapToStandable(player.level(), end);
				if (endGround != null) {
					resolvedEnd = endGround;
				}
			}
			if (ground != null && !ground.equals(start)) {
				PathWalkerClient.LOGGER.info("[{}] on the server: start moved onto the ground, {} to {}", logTag(), start.toShortString(), ground.toShortString());
				resolvedStart = ground;
				teleport();
				return;
			}
		}
		// A replay's tick on the ground can be a jump taken right at an edge, with nothing under the spot (see Replay.stepBack):
		// then it starts from the tick on the ground before.
		if (replay != null && setupApplied && loaded && !floorUnder(player, spot) && replayStepsBack < MAX_REPLAY_STEPS_BACK && Replay.stepBack()) {
			replayStepsBack++;
			settled = 0;
			teleport();
			return;
		}
		boolean inPlace = setupApplied && loaded && player.onGround() && player.distanceToSqr(spot) < (replay != null ? 0.05 : 1.5);
		settled = inPlace ? settled + 1 : 0;
		if (settled >= SETTLE_TICKS) {
			PathWalkerConfig config = navigation.config();
			config.useMpc = true;
			config.legacyController = false;
			config.expertMovement = true;
			config.progressiveOptimization = PROGRESSIVE;
			startHealth = player.getHealth();
			// Every run starts from the same movement state, so its result can't depend on which route ran before it.
			navigation.movement().resetForBenchmark();
			com.pathwalker.navigation.PathSmoother.takeCentredSections();
			com.pathwalker.movement.MovementOptimizer.setDeterministic(!REALTIME_PLANNING);
			com.pathwalker.navigation.AStarPathfinder.setDeterministic(!REALTIME_PLANNING);
			// A fixed number of warm-up plans, so every run starts with the planning code equally compiled.
			int warmUp = navigation.movement().warmUp(player, BENCHMARK_WARM_UP_PLANS, 10_000L);
			PathWalkerClient.LOGGER.info("[{}] start state {} {}: calibration {}, velocity {}, effects {}, loaded chunks {}, sprinting {}, speed attribute {}, yaw {} pitch {}",
				logTag(), current.route().id(), current.profile(), navigation.movement().calibrationSummary() + ", " + warmUp + " warm-up plans", player.getDeltaMovement(),
				player.getActiveEffects().stream().map(e -> e.getEffect().getRegisteredName() + " " + e.getAmplifier()).toList(),
				player.level().getChunkSource().getLoadedChunksCount(), player.isSprinting(), player.getAttributeValue(Attributes.MOVEMENT_SPEED),
				player.getYRot(), player.getXRot());
			tripProcessCpuStart = processCpuNanos();
			tripClientCpuStart = clientCpuNanos();
			tripAllocStart = clientAllocatedBytes();
			if (SEARCH_BENCH > 0 && replay == null) {
				searchBench(player, end);
				record("SEARCHED", "route search benchmark, " + SEARCH_BENCH + " searches", false);
				next();
				return;
			}
			if (replay != null && Replay.SEARCH) {
				// A route search of its own from the replay's spot, standing (PATHWALKER_REPLAY_SEARCH=1).
				PathWalkerClient.LOGGER.info("[replay] searching afresh from {}, standing", player.position());
				player.setYRot(replay.yaw);
				navigation.start(end, false);
			} else if (replay != null) {
				navigation.startOnRoute(end, replay.points, replay.types, replay.complete);
				// The planner as it was: committed to the plan it had chosen, the camera turning as it was.
				boolean resumed = replay.planLabel != null && navigation.movement().resumeFrom(replay.planLabel, replay.committedTicks, replay.turnRate);
				PathWalkerClient.LOGGER.info("[replay] planner carries on with {} ({} ticks held, turning {}): {}", replay.planLabel, replay.committedTicks,
					replay.turnRate, resumed ? "found" : "not a plan it knows, starting fresh");
				// Going as the player was at that tick of the original run.
				player.setYRot(replay.yaw);
				player.setDeltaMovement(replay.velocity);
				player.setSprinting(replay.sprinting);
				PathWalkerClient.LOGGER.info("[replay] started at {} moving {}", player.position(), player.getDeltaMovement());
			} else {
				navigation.start(end, false);
			}
			// Every drawn frame's camera, so smoothness is judged on what's actually on screen, not on tick data.
			PathWalkerClient.benchmark().frameRecorder().start(current.route().id() + "_" + current.profile());
			waited = 0;
			phase = Phase.RUNNING;
		} else if (++waited > TELEPORT_TIMEOUT_TICKS) {
			// This is a test-setup failure, not a navigation one, so say exactly what went wrong with getting there.
			record("INVALID", String.format("Couldn't settle at the start: player at %.1f, %.1f, %.1f, %s, %.1f blocks away, chunks %s",
				player.getX(), player.getY(), player.getZ(), player.onGround() ? "on ground" : "not on ground",
				Math.sqrt(player.distanceToSqr(start.getX() + 0.5, start.getY(), start.getZ() + 0.5)), loaded ? "loaded" : "not loaded"), false);
			next();
		} else if (waited % (remote ? REMOTE_RETELEPORT_TICKS : RETELEPORT_TICKS) == 0 && !inPlace) {
			teleport();
		}
	}

	/**
	 * The area around the start, and the chunks along the straight line to the destination as far as render distance reaches.
	 * The line matters as much as the start: after another route the player arrived from elsewhere, the chunks towards the
	 * destination hadn't come in yet, and the first plan was a partial route instead of the full one a fresh session made.
	 */
	private static boolean surroundingsLoaded(LocalPlayer player, BlockPos start, BlockPos end) {
		int renderChunks = Minecraft.getInstance().options.renderDistance().get() - 1;
		int radius = Math.min(SURROUNDINGS_CHUNKS, renderChunks);
		int cx = start.getX() >> 4;
		int cz = start.getZ() >> 4;
		for (int dx = -radius; dx <= radius; dx++) {
			for (int dz = -radius; dz <= radius; dz++) {
				if (!player.level().getChunkSource().hasChunk(cx + dx, cz + dz)) {
					return false;
				}
			}
		}
		double length = Math.sqrt(start.distSqr(end));
		for (double along = 0.0; along <= length; along += 8.0) {
			double t = length < 1.0 ? 0.0 : along / length;
			int x = (int) Math.floor(start.getX() + (end.getX() - start.getX()) * t) >> 4;
			int z = (int) Math.floor(start.getZ() + (end.getZ() - start.getZ()) * t) >> 4;
			if (Math.max(Math.abs(x - cx), Math.abs(z - cz)) > renderChunks) {
				break;
			}
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					if (!player.level().getChunkSource().hasChunk(x + dx, z + dz)) {
						return false;
					}
				}
			}
		}
		return true;
	}

	private void tickRunning() {
		NavigationController.State state = navigation.state();
		int limit = current.route().maxSeconds() * 20 + PLANNING_ALLOWANCE_TICKS;
		if (minecraft.player != null && minecraft.player.isDeadOrDying()) {
			died = true;
			record("FAIL", "Died: " + navigation.statusMessage(), true);
			navigation.stop();
			next();
			return;
		}
		if (state == NavigationController.State.ARRIVED) {
			judgeArrival();
			next();
		} else if (state == NavigationController.State.FAILED || state == NavigationController.State.IDLE || state == NavigationController.State.PAUSED) {
			record("FAIL", navigation.statusMessage(), true);
			navigation.stop();
			next();
		} else if (++waited > limit) {
			record("FAIL", "Timed out after " + current.route().maxSeconds() + "s: " + navigation.statusMessage(), true);
			navigation.stop();
			next();
		}
	}

	private void judgeArrival() {
		Route route = current.route();
		double detour = detour();
		float healthLost = healthLost();
		if (healthLost > route.maxHealthLost()) {
			record("FAIL", String.format("Lost %.0f health", healthLost), true);
		} else if (detour > route.maxDetour()) {
			record("FAIL", String.format("Detour x%.2f over the limit of x%.2f", detour, route.maxDetour()), true);
		} else {
			record("PASS", "", true);
		}
	}

	private double direct() {
		BlockPos s = resolvedStart;
		BlockPos e = resolvedEnd;
		if (s == null || e == null) {
			return 0.0;
		}
		double dx = e.getX() - s.getX();
		double dz = e.getZ() - s.getZ();
		return Math.sqrt(dx * dx + dz * dz);
	}

	private double detour() {
		double direct = direct();
		return direct < 1.0 ? 1.0 : navigation.travelled() / direct;
	}

	/**
	 * Certification record: with PATHWALKER_CERT_FILE set, every run appends one JSON line there with everything the
	 * certification judges and reports. Kept apart from the shared CSV so its format stays as the dashboard expects it.
	 */
	private void appendCertification(String result, String reason, boolean ran, double seconds, double realSeconds) {
		String file = System.getenv("PATHWALKER_CERT_FILE");
		if (file == null || file.isBlank()) {
			return;
		}
		var movement = navigation.movement();
		com.google.gson.JsonObject o = new com.google.gson.JsonObject();
		o.addProperty("time", Instant.now().toString());
		o.addProperty("commit", System.getenv("PATHWALKER_CERT_COMMIT"));
		o.addProperty("code", codeHash);
		o.addProperty("route", current.route().id());
		o.addProperty("island", current.route().island());
		o.addProperty("map", current.route().map());
		o.addProperty("profile", current.profile());
		o.addProperty("result", result);
		o.addProperty("reason", reason);
		o.addProperty("ran", ran);
		o.addProperty("seconds", seconds);
		o.addProperty("realSeconds", realSeconds);
		o.addProperty("maxSeconds", current.route().maxSeconds());
		o.addProperty("travelled", ran ? navigation.travelled() : 0.0);
		o.addProperty("direct", direct());
		o.addProperty("detour", ran ? detour() : 0.0);
		o.addProperty("died", died);
		o.addProperty("healthLost", ran ? healthLost() : 0.0F);
		o.addProperty("hazards", ran ? movement.hazardTouches() : 0);
		o.addProperty("spins", ran ? movement.spins() : 0);
		o.addProperty("invalidTransitions", ran ? navigation.invalidTransitions() : 0);
		o.addProperty("stalls", ran ? navigation.stallEvents() : 0);
		o.addProperty("loops", ran ? navigation.loops() : 0);
		o.addProperty("collisions", ran ? navigation.collisions() : 0);
		o.addProperty("headHits", ran ? movement.headHits() : 0);
		o.addProperty("replans", ran ? navigation.replans() : 0);
		o.addProperty("localRepairs", ran ? navigation.localRepairs() : 0);
		o.addProperty("missedJumps", ran ? navigation.recovery().missedJumps() : 0);
		o.addProperty("stops", ran ? navigation.stops() : 0);
		o.addProperty("edgeStops", ran ? movement.edgeStops() : 0);
		o.addProperty("planMillis", ran ? navigation.planMillis() : 0.0);
		o.addProperty("peakSearchNodes", ran ? navigation.peakSearchNodes() : 0);
		o.addProperty("startupTicks", ran ? navigation.startupTicks() : -1);
		o.addProperty("optimiseAccepted", ran ? navigation.optimiseAccepted() : 0);
		o.addProperty("optimiseRejected", ran ? navigation.optimiseRejected() : 0);
		o.addProperty("optimiseMillis", ran ? navigation.optimiseMillis() : 0.0);
		o.addProperty("optimiseSlowestMillis", ran ? navigation.optimiseSlowestMillis() : 0.0);
		o.addProperty("movementPlanner", ran ? movement.planBudgetSummary() : "");
		o.addProperty("timing", REALTIME_PLANNING ? "real-time" : "deterministic");
		o.addProperty("meanPredictionError", ran ? movement.meanPredictionError() : 0.0);
		o.addProperty("maxPredictionError", ran ? movement.maxPredictionError() : 0.0);
		o.addProperty("heapMB", usedHeapMegabytes());
		try {
			Path path = Path.of(file);
			if (path.getParent() != null) {
				Files.createDirectories(path.getParent());
			}
			Files.writeString(path, o + System.lineSeparator(), java.nio.charset.StandardCharsets.UTF_8,
				java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
		} catch (IOException e) {
			PathWalkerClient.LOGGER.error("Couldn't write the certification record to {}", file, e);
		}
	}

	/** Java heap in use right now, garbage not yet collected included, so it is an upper figure for what the run needed. */
	private static long usedHeapMegabytes() {
		Runtime runtime = Runtime.getRuntime();
		return (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
	}

	/** The whole game's CPU time so far, every thread: the integrated server's and the renderer's too. */
	private static long processCpuNanos() {
		return java.lang.management.ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os ? os.getProcessCpuTime() : 0L;
	}

	/** The game thread's CPU time so far: ticks, drawing, the movement planner, and route searches in deterministic runs. */
	private static long clientCpuNanos() {
		var threads = java.lang.management.ManagementFactory.getThreadMXBean();
		return threads.isCurrentThreadCpuTimeSupported() ? threads.getCurrentThreadCpuTime() : 0L;
	}

	/** Bytes the game thread has allocated so far. */
	private static long clientAllocatedBytes() {
		return java.lang.management.ManagementFactory.getThreadMXBean() instanceof com.sun.management.ThreadMXBean threads ? threads.getCurrentThreadAllocatedBytes() : 0L;
	}

	private static int searchBenchRepeats() {
		String value = System.getenv("PATHWALKER_SEARCH_BENCH");
		try {
			return value == null ? 0 : Math.max(0, Integer.parseInt(value.trim()));
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	private void searchBench(LocalPlayer player, BlockPos end) {
		Path file = resultsDir.resolve("search-results.csv");
		try {
			Files.createDirectories(resultsDir);
			if (!Files.exists(file)) {
				Files.writeString(file, "time,route,code,repeat,status,expanded,stored,ms,sections,length,cost_ticks,direct,left" + System.lineSeparator(),
					StandardCharsets.UTF_8);
			}
			for (int i = 0; i < SEARCH_BENCH; i++) {
				NavigationController.SearchBench b = navigation.benchmarkSearch(player, end);
				String row = String.join(",", Instant.now().toString(), current.route().id(), codeHash, Integer.toString(i + 1), b.status(),
					Integer.toString(b.expanded()), Integer.toString(b.stored()), String.format("%.3f", b.millis()), Integer.toString(b.sections()),
					fmt(b.length()), fmt(b.cost()), fmt(direct()), fmt(b.left()));
				Files.writeString(file, row + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
				PathWalkerClient.LOGGER.info("[{}] search bench {}/{}: {}", logTag(), i + 1, SEARCH_BENCH, row);
			}
		} catch (IOException e) {
			PathWalkerClient.LOGGER.warn("Could not save a search benchmark result", e);
		}
	}

	private float healthLost() {
		LocalPlayer player = minecraft.player;
		return player == null ? 0.0F : Math.max(0.0F, startHealth - player.getHealth());
	}

	private void record(String result, String reason, boolean ran) {
		Route route = current.route();
		double seconds = ran && navigation.arrivalTicks() > 0 ? navigation.arrivalTicks() / 20.0 : 0.0;
		double realSeconds = (System.nanoTime() - jobStartNanos) / 1.0E9;
		var movement = navigation.movement();
		String row = String.join(",",
			Instant.now().toString(), suite.name(), route.id(), route.island(), route.map(), route.generic() ? "generic" : "island-map", route.category(), route.difficulty(),
			current.profile(), codeHash, result, quote(reason),
			fmt(seconds), fmt(ran && seconds > 0 ? navigation.travelled() / seconds : 0.0), fmt(ran ? navigation.maxSpeed() : 0.0),
			fmt(ran ? navigation.travelled() : 0.0), fmt(direct()), fmt(ran ? detour() : 0.0),
			Integer.toString(ran ? navigation.collisions() : 0), Integer.toString(ran ? movement.headHits() : 0), Integer.toString(ran ? movement.spins() : 0),
			Integer.toString(ran ? movement.cameraSnaps() : 0), Integer.toString(ran ? navigation.stops() : 0), Integer.toString(ran ? navigation.recovery().missedJumps() : 0),
			Integer.toString(ran ? navigation.replans() + navigation.localRepairs() + navigation.stallEvents() : 0), Integer.toString(ran ? navigation.replans() : 0),
			Integer.toString(ran ? navigation.localRepairs() : 0), Integer.toString(ran ? navigation.stallEvents() : 0),
			String.format("%.5f", ran ? movement.meanPredictionError() : 0.0), String.format("%.4f", ran ? movement.maxPredictionError() : 0.0),
			fmt(ran ? navigation.planMillis() : 0.0), Integer.toString(ran ? navigation.peakSearchNodes() : 0), fmt(ran ? healthLost() : 0.0), fmt(realSeconds), Integer.toString(ran ? movement.hazardTouches() : 0),
			fmt(ran ? Math.max(0, navigation.startupTicks()) / 20.0 : 0.0), fmt(ran ? navigation.stillTicks() / 20.0 : 0.0),
			Long.toString(ran ? com.pathwalker.navigation.AStarPathfinder.totalSearches() : 0L), Long.toString(ran ? com.pathwalker.navigation.AStarPathfinder.totalExpanded() : 0L),
			fmt(ran ? com.pathwalker.navigation.AStarPathfinder.totalSearchMillis() : 0.0), fmt(ran ? movement.planMillisTotal() : 0.0), fmt(ran ? navigation.optimiseMillis() : 0.0),
			fmt(ran ? (clientCpuNanos() - tripClientCpuStart) / 1.0E6 : 0.0), fmt(ran ? (processCpuNanos() - tripProcessCpuStart) / 1.0E6 : 0.0),
			fmt(ran ? (clientAllocatedBytes() - tripAllocStart) / (1024.0 * 1024.0) : 0.0), Long.toString(usedHeapMegabytes()));
		appendRow(row);
		appendCertification(result, reason, ran, seconds, realSeconds);
		PathWalkerClient.LOGGER.info(
			"[{}] planning {} ms, peak search {} nodes, movement planner {} ({} timing), corridor sections centred {}, startup {} ticks, "
				+ "route optimisation {} ({} windows accepted, {} rejected, {} ms total, slowest step {} ms), heap {} MB, {}",
			logTag(), fmt(ran ? navigation.planMillis() : 0.0), ran ? navigation.peakSearchNodes() : 0,
			ran ? movement.planBudgetSummary() : "-", REALTIME_PLANNING ? "real-time" : "deterministic",
			com.pathwalker.navigation.PathSmoother.takeCentredSections(), ran ? navigation.startupTicks() : -1,
			PROGRESSIVE ? "progressive" : "whole route", ran ? navigation.optimiseAccepted() : 0, ran ? navigation.optimiseRejected() : 0,
			fmt(ran ? navigation.optimiseMillis() : 0.0), fmt(ran ? navigation.optimiseSlowestMillis() : 0.0), usedHeapMegabytes(),
			WITH_AOTV ? navigation.flightSummary() : "no teleport item");
		// Failures always keep their trace. PATHWALKER_TRACE_ALL keeps passing runs' traces too, for debugging one route.
		if (ran && (result.equals("FAIL") || System.getenv("PATHWALKER_TRACE_ALL") != null)) {
			saveTrace(route, reason);
		}
		// Spins are rare and hard to reproduce, so the ticks around each one are always kept, whatever the result.
		if (ran && movement.spins() > 0) {
			saveLines(route, "spins", movement.spinTraceLines());
		}
		if (ran) {
			PathWalkerClient.LOGGER.info("[frames] {}; test clock: {}", PathWalkerClient.benchmark().frameRecorder().stop().toRow(), TestClock.summaryAndReset());
		}
		outcomes.add(new Outcome(route.id(), current.profile(), result, reason, seconds));
		PathWalkerClient.LOGGER.info("[{}] {} {} {} {}s detour x{} coll {} spins {} replans {} hazards {} edge-stops {} ({} ticks) invalid {} stalls {} loops {} from {} to {}{}", logTag(), result, route.id(), current.profile(),
			fmt(seconds), fmt(ran ? detour() : 0.0), ran ? navigation.collisions() : 0, ran ? movement.spins() : 0, ran ? navigation.replans() : 0, ran ? movement.hazardTouches() : 0,
			ran ? movement.edgeStops() : 0, ran ? movement.edgeStopTicks() : 0, ran ? navigation.invalidTransitions() : 0, ran ? navigation.stallEvents() : 0, ran ? navigation.loops() : 0,
			resolvedStart == null ? "-" : resolvedStart.toShortString(), resolvedEnd == null ? "-" : resolvedEnd.toShortString(), reason.isEmpty() ? "" : " | " + reason);
		chat(route.id() + " [" + current.profile() + "]: " + result + (seconds > 0 ? String.format(" %.1fs", seconds) : "") + (reason.isEmpty() ? "" : " - " + reason));
	}

	/** A failed run's last thirty seconds, tick by tick, so the cause can be read back. Successful runs keep nothing. */
	private void saveTrace(Route route, String reason) {
		try {
			Path dir = resultsDir.resolve("traces");
			Files.createDirectories(dir);
			String name = Instant.now().toString().replace(':', '-') + "_" + route.id() + "_" + current.profile() + ".log";
			List<String> lines = new ArrayList<>();
			lines.add("route " + route.id() + " " + current.profile() + " code " + codeHash + " map " + route.map());
			lines.add("from " + (resolvedStart == null ? "-" : resolvedStart.toShortString()) + " to " + (resolvedEnd == null ? "-" : resolvedEnd.toShortString()) + " | " + reason);
			lines.addAll(navigation.movement().traceLines());
			lines.addAll(blockDump());
			Files.write(dir.resolve(name), lines, StandardCharsets.UTF_8);
			// What the walker decided along the way, beside the trace (tools/run-report.js reads both).
			TripLog.event("trace-saved", "reason", reason);
			TripLog.save(dir.resolve(name.replace(".log", ".events.jsonl")));
			if (TripLog.ENABLED) {
				// Predicted against actual, tick by tick (tools/predcheck.js reads it).
				Files.write(dir.resolve(name.replace(".log", ".predict.log")), navigation.movement().predictionLines(), StandardCharsets.UTF_8);
			}
			PathWalkerClient.LOGGER.info("[{}] trace saved to {}", logTag(), dir.resolve(name));
		} catch (IOException e) {
			PathWalkerClient.LOGGER.warn("Could not save a failure trace", e);
		}
	}

	private void saveLines(Route route, String kind, List<String> body) {
		try {
			Path dir = resultsDir.resolve("traces");
			Files.createDirectories(dir);
			String name = Instant.now().toString().replace(':', '-') + "_" + route.id() + "_" + current.profile() + "_" + kind + ".log";
			List<String> lines = new ArrayList<>();
			lines.add("route " + route.id() + " " + current.profile() + " code " + codeHash + " map " + route.map());
			lines.addAll(body);
			Files.write(dir.resolve(name), lines, StandardCharsets.UTF_8);
			PathWalkerClient.LOGGER.info("[{}] {} saved to {}", logTag(), kind, dir.resolve(name));
		} catch (IOException e) {
			PathWalkerClient.LOGGER.warn("Could not save " + kind, e);
		}
	}

	/** PATHWALKER_DUMP=x,y,z lists the non-air blocks within two blocks of that spot, for reading a trace's surroundings. */
	private static List<String> blockDump() {
		String spot = System.getenv("PATHWALKER_DUMP");
		net.minecraft.client.multiplayer.ClientLevel level = Minecraft.getInstance().level;
		if (spot == null || spot.isBlank() || level == null) {
			return List.of();
		}
		String[] parts = spot.split(",");
		int cx = Integer.parseInt(parts[0].trim());
		int cy = Integer.parseInt(parts[1].trim());
		int cz = Integer.parseInt(parts[2].trim());
		List<String> lines = new ArrayList<>();
		lines.add("blocks around " + spot);
		for (int y = cy - 2; y <= cy + 6; y++) {
			for (int x = cx - 2; x <= cx + 2; x++) {
				for (int z = cz - 2; z <= cz + 2; z++) {
					BlockPos pos = new BlockPos(x, y, z);
					net.minecraft.world.level.block.state.BlockState state = level.getBlockState(pos);
					if (!state.isAir()) {
						net.minecraft.world.phys.shapes.VoxelShape shape = state.getCollisionShape(level, pos);
						lines.add(x + " " + y + " " + z + " " + state + (shape.isEmpty() ? " (no collision)" : " box " + shape.bounds()));
					}
				}
			}
		}
		return lines;
	}

	private void appendRow(String row) {
		try {
			Files.createDirectories(resultsDir);
			Path file = resultsDir.resolve(genericMode ? GENERIC_RESULTS : ISLAND_RESULTS);
			if (!Files.exists(file)) {
				Files.writeString(file, HEADER + System.lineSeparator(), StandardCharsets.UTF_8);
			}
			Files.writeString(file, row + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
		} catch (IOException e) {
			PathWalkerClient.LOGGER.warn("Could not save an island result", e);
		}
	}

	/** Routes finished before, on this exact code and map version, which a resumed session doesn't need to repeat. */
	private Set<String> readDone() {
		Set<String> done = new HashSet<>();
		Path file = resultsDir.resolve(genericMode ? GENERIC_RESULTS : ISLAND_RESULTS);
		if (!Files.exists(file)) {
			return done;
		}
		try {
			for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
				String[] cells = line.split(",", -1);
				if (cells.length > 10 && !cells[0].equals("time")) {
					done.add(cells[2] + "|" + cells[8] + "|" + cells[9] + "|" + cells[4]);
				}
			}
		} catch (IOException e) {
			PathWalkerClient.LOGGER.warn("Could not read earlier island results", e);
		}
		return done;
	}

	private String key(Job job) {
		return job.route().id() + "|" + job.profile() + "|" + codeHash + "|" + job.route().map();
	}

	private int readCycle() {
		Path file = findProjectDir() == null ? null : findProjectDir().resolve("benchmark-results").resolve(genericMode ? GENERIC_CYCLE : ISLAND_CYCLE);
		try {
			return file != null && Files.exists(file) ? Integer.parseInt(Files.readString(file).trim()) : 0;
		} catch (IOException | NumberFormatException e) {
			return 0;
		}
	}

	private void bumpCycle() {
		try {
			Files.createDirectories(resultsDir);
			Files.writeString(resultsDir.resolve(genericMode ? GENERIC_CYCLE : ISLAND_CYCLE), Integer.toString(readCycle() + 1));
		} catch (IOException e) {
			PathWalkerClient.LOGGER.warn("Could not save the regression cycle", e);
		}
	}

	private void finishSuite() {
		long passed = outcomes.stream().filter(outcome -> outcome.result().equals("PASS")).count();
		long failed = outcomes.stream().filter(outcome -> outcome.result().equals("FAIL")).count();
		long invalid = outcomes.stream().filter(outcome -> outcome.result().equals("INVALID")).count();
		double took = (System.nanoTime() - suiteStartNanos) / 1.0E9;
		boolean overBudget = suite.budgetSeconds > 0 && took > suite.budgetSeconds;
		summary = String.format("%s: %d passed, %d failed, %d invalid in %.0fs%s", suite, passed, failed, invalid, took,
			suite.budgetSeconds == 0 ? "" : overBudget ? " (OVER the " + suite.budgetSeconds + "s budget)" : " (budget " + suite.budgetSeconds + "s)");
		PathWalkerClient.LOGGER.info("[{}] {}", logTag(), summary);
		if (suite == Suite.REGRESSION) {
			bumpCycle();
		}
		complete(summary);
	}

	private void complete(String message) {
		com.pathwalker.movement.MovementOptimizer.setDeterministic(false);
		com.pathwalker.navigation.AStarPathfinder.setDeterministic(false);
		PathWalkerConfig config = navigation.config();
		config.useMpc = savedUseMpc;
		config.expertMovement = savedExpert;
		config.progressiveOptimization = savedProgressive;
		config.legacyController = false;
		IntegratedServer server = minecraft.getSingleplayerServer();
		if (remote) {
			RemoteLab.tearDown(minecraft);
		} else if (server != null && minecraft.player != null) {
			UUID id = minecraft.player.getUUID();
			server.execute(() -> {
				ServerPlayer player = server.getPlayerList().getPlayer(id);
				if (player != null) {
					applyProfile(player, false);
				}
			});
		}
		phase = Phase.IDLE;
		finished = true;
		chat(message);
	}

	/** Nearest place to stand in this column, within a few blocks up or down, or null. */
	static BlockPos snapToStandable(net.minecraft.world.level.Level level, BlockPos pos) {
		level.getChunk(pos.getX() >> 4, pos.getZ() >> 4);
		for (int offset = 0; offset <= SNAP_RANGE; offset++) {
			if (isStandable(level, pos.above(offset))) {
				return pos.above(offset);
			}
			if (isStandable(level, pos.below(offset))) {
				return pos.below(offset);
			}
		}
		return null;
	}

	static boolean isStandable(net.minecraft.world.level.Level level, BlockPos pos) {
		return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty()
			&& level.getBlockState(pos.above()).getCollisionShape(level, pos.above()).isEmpty()
			&& !level.getFluidState(pos).is(FluidTags.LAVA) && !level.getFluidState(pos.above()).is(FluidTags.LAVA)
			&& !level.getFluidState(pos.below()).is(FluidTags.LAVA)
			&& (!level.getBlockState(pos.below()).getCollisionShape(level, pos.below()).isEmpty() || level.getFluidState(pos.below()).is(FluidTags.WATER));
	}

	/**
	 * A plain search sharing no code with the bot's pathfinder, over moves anyone can make without effects: one block up,
	 * down up to three, through water. It decides whether a route is fair to judge the bot on at all.
	 */
	/**
	 * Every place to stand near a route endpoint. A fixed height gives just that spot. A height taken from the world gives every
	 * standable height in the nearest columns that have any, top first, so the connection check can choose among them.
	 */
	private static List<BlockPos> candidates(ServerLevel level, BlockPos pos) {
		List<BlockPos> found = new ArrayList<>();
		if (pos.getY() != SURFACE_Y) {
			BlockPos snapped = snapToStandable(level, pos);
			if (snapped != null) {
				found.add(snapped);
			}
			return found;
		}
		for (int radius = 0; radius <= SURFACE_SEARCH_RADIUS && found.isEmpty(); radius++) {
			for (int dx = -radius; dx <= radius; dx++) {
				for (int dz = -radius; dz <= radius; dz++) {
					if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) {
						continue;
					}
					int x = pos.getX() + dx;
					int z = pos.getZ() + dz;
					level.getChunk(x >> 4, z >> 4);
					for (int y = level.getMaxY(); y > level.getMinY() && found.size() < MAX_ENDPOINT_CANDIDATES; y--) {
						BlockPos candidate = new BlockPos(x, y, z);
						var floor = level.getBlockState(candidate.below());
						if (isStandable(level, candidate) && !floor.is(net.minecraft.world.level.block.Blocks.BARRIER) && !floor.is(net.minecraft.tags.BlockTags.LEAVES)) {
							found.add(candidate);
						}
					}
				}
			}
		}
		return found;
	}

	static boolean walkingRouteExists(ServerLevel level, BlockPos start, BlockPos end) {
		return walkingRouteReach(level, start, List.of(end)) != null;
	}

	/**
	 * The first of the targets, in the order given, that a plain walking search from start can reach, or null if none. The order
	 * decides, not which one the search happens to touch first, so a route's destination doesn't quietly change from the
	 * village on the surface to a cave under it just because the cave was nearer.
	 */
	static BlockPos walkingRouteReach(ServerLevel level, BlockPos start, List<BlockPos> targets) {
		return walkingRouteReach(level, start, targets, CHECK_MARGIN, CHECK_NODES, false);
	}

	/** PATHWALKER_POTION_CHECK=0: God Potion legs are checked with plain walking only, as before 2026-12-06. */
	private static final boolean POTION_CHECK = !"0".equals(System.getenv("PATHWALKER_POTION_CHECK"));
	/** Whether the last connection check stopped at its node limit rather than running out of places to go. */
	private static boolean checkRanOut;
	/** The potion's moves for the connection check: highest jump up, longest fall, longest gap jump (blocks along). */
	private static final int POTION_RISE = 3;
	private static final int POTION_FALL = 6;
	private static final int POTION_GAP = 4;

	/**
	 * The same, searching further round the ends and longer (cave levels join through ramps far outside the usual box), and
	 * with the potion's moves too when potion is set.
	 */
	static BlockPos walkingRouteReach(ServerLevel level, BlockPos start, List<BlockPos> targets, int margin, int maxNodes, boolean potion) {
		int minX = start.getX();
		int maxX = start.getX();
		int minZ = start.getZ();
		int maxZ = start.getZ();
		for (BlockPos target : targets) {
			minX = Math.min(minX, target.getX());
			maxX = Math.max(maxX, target.getX());
			minZ = Math.min(minZ, target.getZ());
			maxZ = Math.max(maxZ, target.getZ());
		}
		minX -= margin;
		maxX += margin;
		minZ -= margin;
		maxZ += margin;
		Deque<BlockPos> open = new ArrayDeque<>();
		Set<BlockPos> seen = new HashSet<>();
		open.add(start);
		seen.add(start);
		BlockPos[] firstReached = new BlockPos[targets.size()];
		while (!open.isEmpty() && seen.size() < maxNodes) {
			BlockPos node = open.poll();
			for (int i = 0; i < targets.size(); i++) {
				BlockPos target = targets.get(i);
				if (firstReached[i] == null && Math.abs(node.getX() - target.getX()) <= 1 && Math.abs(node.getZ() - target.getZ()) <= 1 && Math.abs(node.getY() - target.getY()) <= 1) {
					firstReached[i] = target;
					if (i == 0) {
						return target;
					}
				}
			}
			for (int[] step : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
				if (potion) {
					potionMoves(level, node, step, minX, maxX, minZ, maxZ, seen, open);
				}
				for (int dy = 1; dy >= (potion ? -POTION_FALL : -3); dy--) {
					BlockPos next = node.offset(step[0], dy, step[1]);
					if (next.getX() < minX || next.getX() > maxX || next.getZ() < minZ || next.getZ() > maxZ) {
						break;
					}
					if (dy == 1 && !level.getBlockState(node.above(2)).getCollisionShape(level, node.above(2)).isEmpty()) {
						continue;
					}
					if (isStandable(level, next)) {
						if (seen.add(next)) {
							open.add(next);
						}
						break;
					}
					if (!level.getBlockState(next.above()).getCollisionShape(level, next.above()).isEmpty() && dy <= 0) {
						break;
					}
				}
			}
		}
		checkRanOut |= seen.size() >= maxNodes;
		for (BlockPos reached : firstReached) {
			if (reached != null) {
				return reached;
			}
		}
		return null;
	}

	/**
	 * The God Potion's moves from one spot, one way: a jump up 2 or 3 onto the next block with room over the head for it, and
	 * a jump across a gap of up to three open columns, from 2 up to 3 down, with nothing in the way at body height.
	 */
	private static void potionMoves(ServerLevel level, BlockPos node, int[] step, int minX, int maxX, int minZ, int maxZ, Set<BlockPos> seen, Deque<BlockPos> open) {
		for (int rise = 2; rise <= POTION_RISE; rise++) {
			BlockPos next = node.offset(step[0], rise, step[1]);
			if (inBox(next, minX, maxX, minZ, maxZ) && clearAbove(level, node, 2, rise + 1) && isStandable(level, next) && seen.add(next)) {
				open.add(next);
			}
		}
		for (int distance = 2; distance <= POTION_GAP; distance++) {
			BlockPos column = node.offset(step[0] * distance, 0, step[1] * distance);
			if (!inBox(column, minX, maxX, minZ, maxZ)) {
				return;
			}
			for (int dy = 2; dy >= -3; dy--) {
				BlockPos landing = column.above(dy);
				if (!isStandable(level, landing)) {
					continue;
				}
				int top = Math.max(dy, 0) + 1;
				boolean clear = clearAbove(level, node, 2, top + 1);
				for (int i = 1; i < distance && clear; i++) {
					clear = clearAbove(level, node.offset(step[0] * i, 0, step[1] * i), 0, top);
				}
				if (clear && seen.add(landing)) {
					open.add(landing);
				}
				break;
			}
		}
	}

	private static boolean inBox(BlockPos pos, int minX, int maxX, int minZ, int maxZ) {
		return pos.getX() >= minX && pos.getX() <= maxX && pos.getZ() >= minZ && pos.getZ() <= maxZ;
	}

	/** Nothing solid in the blocks from this many over pos to that many over it, both included. */
	private static boolean clearAbove(ServerLevel level, BlockPos pos, int from, int to) {
		for (int k = from; k <= to; k++) {
			BlockPos p = pos.above(k);
			if (!level.getBlockState(p).getCollisionShape(level, p).isEmpty() || level.getFluidState(p).is(FluidTags.LAVA)) {
				return false;
			}
		}
		return true;
	}

	public static List<Route> loadRoutes(Path file) throws IOException {
		JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
		List<Route> routes = new ArrayList<>();
		Set<String> ids = new HashSet<>();
		for (JsonElement element : root.getAsJsonArray("routes")) {
			JsonObject o = element.getAsJsonObject();
			String id = o.get("id").getAsString();
			if (!ids.add(id)) {
				throw new IllegalArgumentException("Duplicate route id " + id);
			}
			JsonObject safety = o.has("safety") ? o.getAsJsonObject("safety") : new JsonObject();
			JsonObject pass = o.has("pass") ? o.getAsJsonObject("pass") : new JsonObject();
			// Island routes name their island; generic routes name their terrain course instead.
			String place = (o.has("island") ? o.get("island") : o.get("terrain")).getAsString();
			routes.add(new Route(id, place, o.get("map").getAsString(),
				!o.has("coords") || o.get("coords").getAsString().equals("relative"),
				pos(o.getAsJsonArray("start")), pos(o.getAsJsonArray("end")),
				o.get("category").getAsString(), o.get("difficulty").getAsString(), strings(o.getAsJsonArray("profiles")),
				o.get("maxSeconds").getAsInt(),
				safety.has("maxHealthLost") ? safety.get("maxHealthLost").getAsFloat() : 0.0F,
				pass.has("maxDetour") ? pass.get("maxDetour").getAsDouble() : 2.0,
				o.has("tags") ? strings(o.getAsJsonArray("tags")) : List.of()));
		}
		return routes;
	}

	/** [x, y, z], or [x, z] to take the ground height from the world itself when the route is checked. */
	private static BlockPos pos(JsonArray array) {
		if (array.size() == 2) {
			return new BlockPos(array.get(0).getAsInt(), SURFACE_Y, array.get(1).getAsInt());
		}
		return new BlockPos(array.get(0).getAsInt(), array.get(1).getAsInt(), array.get(2).getAsInt());
	}

	/**
	 * The open ground at this column: the highest place a player can stand, found by walking down from the top of the world.
	 * The stored heightmap isn't trusted, since captured maps can carry stale heightmaps and invisible barrier roofs, and
	 * nobody plans a route across a barrier roof.
	 */
	private static BlockPos surface(ServerLevel level, BlockPos pos) {
		if (pos.getY() != SURFACE_Y) {
			return pos;
		}
		// Endpoints are picked by eye from a top-down picture, so one can land a few blocks off an island's edge. Then the nearest
		// column with real ground is used instead, searched in widening rings.
		for (int radius = 0; radius <= SURFACE_SEARCH_RADIUS; radius++) {
			for (int dx = -radius; dx <= radius; dx++) {
				for (int dz = -radius; dz <= radius; dz++) {
					if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) {
						continue;
					}
					BlockPos found = columnSurface(level, pos.getX() + dx, pos.getZ() + dz);
					if (found != null) {
						return found;
					}
				}
			}
		}
		return new BlockPos(pos.getX(), level.getMinY(), pos.getZ());
	}

	private static BlockPos columnSurface(ServerLevel level, int x, int z) {
		level.getChunk(x >> 4, z >> 4);
		for (int y = level.getMaxY(); y > level.getMinY(); y--) {
			BlockPos candidate = new BlockPos(x, y, z);
			var floor = level.getBlockState(candidate.below());
			if (isStandable(level, candidate) && !floor.is(net.minecraft.world.level.block.Blocks.BARRIER) && !floor.is(net.minecraft.tags.BlockTags.LEAVES)) {
				return candidate;
			}
		}
		return null;
	}

	private static List<String> strings(JsonArray array) {
		List<String> values = new ArrayList<>();
		for (JsonElement element : array) {
			values.add(element.getAsString());
		}
		return List.copyOf(values);
	}

	/** A short fingerprint of the mod's compiled code, so results from different code are never mixed up when resuming. */
	private static String codeHash() {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-1");
			Map<String, byte[]> classes = new LinkedHashMap<>();
			for (Path root : FabricLoader.getInstance().getModContainer(PathWalkerClient.MOD_ID).orElseThrow().getRootPaths()) {
				try (Stream<Path> files = Files.walk(root)) {
					for (Path path : files.filter(p -> p.toString().endsWith(".class")).sorted().toList()) {
						try (InputStream in = Files.newInputStream(path)) {
							classes.put(root.relativize(path).toString(), in.readAllBytes());
						}
					}
				}
			}
			for (Map.Entry<String, byte[]> entry : classes.entrySet()) {
				digest.update(entry.getKey().getBytes(StandardCharsets.UTF_8));
				digest.update(entry.getValue());
			}
			StringBuilder hex = new StringBuilder();
			for (byte b : digest.digest()) {
				hex.append(String.format("%02x", b));
			}
			return hex.substring(0, 12);
		} catch (Exception e) {
			return "unknown";
		}
	}

	private static String fmt(double value) {
		return String.format("%.2f", value);
	}

	private static String quote(String text) {
		return "\"" + text.replace('"', '\'').replace(',', ';') + "\"";
	}

	private void chat(String message) {
		if (minecraft.player != null) {
			minecraft.player.sendSystemMessage(Component.literal(com.pathwalker.PathWalkerClient.TAG + message));
		}
	}
}
