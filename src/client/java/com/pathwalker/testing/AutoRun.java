package com.pathwalker.testing;

import com.pathwalker.PathWalkerClient;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;

/**
 * Development only, and does nothing unless PATHWALKER_AUTORUN is set. Runs benchmarks in the ordinary game client, then
 * closes it. The game test harness steps time by hand, so only a normal client shows what real-time play actually looks like.
 * With PATHWALKER_ISLAND_MAP set to an island name, the world it opens is taken to be that island's real map, and the island's
 * imported routes run instead of the lanes.
 */
public final class AutoRun {
	private static final int WORLD_SETTLE_TICKS = 100;

	private final boolean enabled = System.getenv("PATHWALKER_AUTORUN") != null;
	private int ticksInWorld;
	private boolean started;
	private boolean islandMode;
	private MapInspector inspector;
	private AotvTest aotvTest;
	private SandTest sandTest;

	public void tick(Minecraft client, BenchmarkRunner benchmark, IslandBenchmark islands) {
		if (!enabled || client.player == null) {
			return;
		}
		client.options.pauseOnLostFocus = false;
		if (inspector != null) {
			inspector.tick(client);
			if (inspector.isFinished()) {
				PathWalkerClient.LOGGER.info("[autorun] finished");
				client.stop();
			}
			return;
		}
		if (sandTest != null) {
			sandTest.tick(client);
			if (sandTest.isFinished()) {
				PathWalkerClient.LOGGER.info("[autorun] finished");
				client.stop();
			}
			return;
		}
		if (aotvTest != null) {
			aotvTest.tick(client, PathWalkerClient.aotv());
			if (aotvTest.isFinished()) {
				PathWalkerClient.LOGGER.info("[autorun] finished");
				client.stop();
			}
			return;
		}
		if (!started && ++ticksInWorld >= WORLD_SETTLE_TICKS) {
			started = true;
			// Trips by Aspect of the Void come before any walking suite: they are a system of their own.
			String sand = System.getenv("PATHWALKER_SAND");
			if (sand != null && !sand.isBlank()) {
				if ("third".equals(System.getenv("PATHWALKER_CAMERA"))) {
					client.options.setCameraType(CameraType.THIRD_PERSON_BACK);
				}
				sandTest = SandTest.parse(sand);
				return;
			}
			String aotvRoutes = System.getenv("PATHWALKER_AOTV_ROUTES");
			if (aotvRoutes != null && !aotvRoutes.isBlank()) {
				aotvTest = AotvTest.parse(aotvRoutes);
				return;
			}
			if ("third".equals(System.getenv("PATHWALKER_CAMERA"))) {
				client.options.setCameraType(CameraType.THIRD_PERSON_BACK);
			}
			String island = System.getenv("PATHWALKER_ISLAND_MAP");
			String inspect = System.getenv("PATHWALKER_INSPECT");
			String probe = System.getenv("PATHWALKER_PROBE");
			String error;
			if (probe != null && !probe.isBlank() && client.getSingleplayerServer() != null) {
				var server = client.getSingleplayerServer();
				java.nio.file.Path out = java.nio.file.Path.of(env("PATHWALKER_PROJECT_DIR", "."), "benchmark-results", "probe-" + env("PATHWALKER_PROBE_NAME", "map") + ".txt");
				server.submit(() -> {
					try {
						if (probe.startsWith("trees:")) {
							MapProbe.trees(server.overworld(), probe, out);
						} else if (probe.startsWith("crops:")) {
							MapProbe.crops(server.overworld(), probe, out);
						} else if (probe.split(",").length == 7) {
							MapProbe.flood(server.overworld(), probe, out);
						} else {
							MapProbe.run(server.overworld(), probe, out);
						}
					} catch (java.io.IOException | RuntimeException e) {
						PathWalkerClient.LOGGER.error("[probe] failed", e);
					}
				}).join();
				PathWalkerClient.LOGGER.info("[autorun] finished");
				client.stop();
				return;
			} else if (inspect != null && !inspect.isBlank()) {
				try {
					inspector = MapInspector.load(java.nio.file.Path.of(inspect));
					error = null;
				} catch (java.io.IOException | RuntimeException e) {
					error = "Couldn't read viewpoints: " + e.getMessage();
				}
			} else if (island != null && !island.isBlank()) {
				islandMode = true;
				IslandBenchmark.Suite suite = IslandBenchmark.Suite.valueOf(env("PATHWALKER_SUITE", "FOCUSED").toUpperCase());
				error = islands.start(suite, List.of(island), false, island, profiles());
			} else {
				benchmark.recordFrames(true);
				error = benchmark.start(parseModes(), parseSetups(), Arrays.asList(env("PATHWALKER_LANES", "turns").split(",")));
			}
			if (error != null) {
				PathWalkerClient.LOGGER.error("Auto-run could not start: {}", error);
				client.stop();
			}
		}
		if (started && (islandMode ? islands.isFinished() : benchmark.isFinished())) {
			PathWalkerClient.LOGGER.info("[autorun] finished");
			client.stop();
		}
	}

	private static String env(String name, String fallback) {
		String value = System.getenv(name);
		return value == null || value.isBlank() ? fallback : value;
	}

	private static List<String> profiles() {
		String value = System.getenv("PATHWALKER_PROFILES");
		return value == null || value.isBlank() ? List.of() : List.of(value.split(","));
	}

	private static List<BenchmarkRunner.Mode> parseModes() {
		List<BenchmarkRunner.Mode> modes = new ArrayList<>();
		for (String name : env("PATHWALKER_MODES", "v2,expert").split(",")) {
			modes.add(name.equals("v2") ? BenchmarkRunner.Mode.V2 : BenchmarkRunner.Mode.EXPERT);
		}
		return modes;
	}

	private static List<BenchmarkRunner.Setup> parseSetups() {
		List<String> names = Arrays.asList(env("PATHWALKER_SETUPS", "standard,combo").split(","));
		List<BenchmarkRunner.Setup> setups = new ArrayList<>();
		for (BenchmarkRunner.Setup setup : BenchmarkRunner.Setup.values()) {
			if (names.contains(setup.label)) {
				setups.add(setup);
			}
		}
		return setups;
	}
}
