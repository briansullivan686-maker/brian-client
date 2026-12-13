package com.pathwalker.testing;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.aotv.AotvTravel;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Development only: flies a list of trips by Aspect of the Void, one after another, in a local world, and logs how each
 * went. PATHWALKER_AOTV_ROUTES holds them as "name:x,y,z>x,y,z;name:x,z>x,z"; a place given as x,z is the top of that
 * column. Each trip starts with the player put at its start, on the ground, at full health, with the item in the hotbar.
 * A trip passes when the pilot says it arrived and no health was lost. tools/aotv-test.ps1 runs an island's routes this way.
 */
public final class AotvTest {
	private record Trip(String name, int[] from, int[] to) {}

	private enum Phase { NEXT, PLACING, FLYING, FINISHED }

	private static final int SETTLE_TICKS = 30;
	private static final int PLACE_TIMEOUT_TICKS = 400;
	private static final int TRIP_TIMEOUT_TICKS = 1800;
	/**
	 * PATHWALKER_AOTV_BY_WALKER: each trip is set off as a player's Go sets it off, by the walker, which hands stretches to
	 * the pilot and walks the rest. For watching that kind of trip (its status HUD, say); the pilot's own checks are the usual run.
	 */
	private static final boolean BY_WALKER = System.getenv("PATHWALKER_AOTV_BY_WALKER") != null;
	/** PATHWALKER_PROFILES=enhanced: every trip with Speed VIII and Jump Boost IV, a God Potion's movement, as the island runs give it. */
	private static final boolean ENHANCED = IslandBenchmark.ENHANCED.equals(System.getenv("PATHWALKER_PROFILES"));

	private final List<Trip> trips = new ArrayList<>();
	private Phase phase = Phase.NEXT;
	private int index = -1;
	private int ticks;
	private int settled;
	private volatile BlockPos start;
	private volatile BlockPos goal;
	private float startHealth;
	private int passed;
	private int failed;

	public static AotvTest parse(String text) {
		AotvTest test = new AotvTest();
		for (String part : text.split(";")) {
			if (part.isBlank()) {
				continue;
			}
			String[] named = part.trim().split(":", 2);
			String[] ends = named[1].split(">");
			test.trips.add(new Trip(named[0], numbers(ends[0]), numbers(ends[1])));
		}
		return test;
	}

	private static int[] numbers(String text) {
		String[] parts = text.trim().split(",");
		int[] values = new int[parts.length];
		for (int i = 0; i < parts.length; i++) {
			values[i] = Integer.parseInt(parts[i].trim());
		}
		return values;
	}

	public boolean isFinished() {
		return phase == Phase.FINISHED;
	}

	public void tick(Minecraft client, AotvTravel aotv) {
		LocalPlayer player = client.player;
		var server = client.getSingleplayerServer();
		if (player == null || server == null) {
			return;
		}
		if (player.isDeadOrDying()) {
			// A trip that ended in a death mustn't take the rest with it.
			player.respawn();
			return;
		}
		switch (phase) {
			case NEXT -> {
				if (++index >= trips.size()) {
					PathWalkerClient.LOGGER.info("[aotv-test] {} passed, {} failed", passed, failed);
					phase = Phase.FINISHED;
					return;
				}
				Trip trip = trips.get(index);
				start = null;
				goal = null;
				ticks = 0;
				settled = 0;
				UUID id = player.getUUID();
				server.execute(() -> {
					ServerPlayer serverPlayer = server.getPlayerList().getPlayer(id);
					if (serverPlayer == null) {
						return;
					}
					ServerLevel level = server.overworld();
					BlockPos from = resolve(level, trip.from());
					BlockPos to = resolve(level, trip.to());
					IslandBenchmark.applyProfile(serverPlayer, ENHANCED);
					serverPlayer.setHealth(serverPlayer.getMaxHealth());
					serverPlayer.getFoodData().setFoodLevel(20);
					VoidAspect.give(serverPlayer);
					serverPlayer.teleportTo(level, from.getX() + 0.5, from.getY(), from.getZ() + 0.5, Set.of(), 0.0F, 0.0F, true);
					serverPlayer.setDeltaMovement(0.0, 0.0, 0.0);
					serverPlayer.resetFallDistance();
					goal = to;
					start = from;
				});
				phase = Phase.PLACING;
			}
			case PLACING -> {
				BlockPos from = start;
				boolean inPlace = from != null && player.onGround() && player.distanceToSqr(from.getX() + 0.5, from.getY(), from.getZ() + 0.5) < 4.0;
				settled = inPlace ? settled + 1 : 0;
				if (settled >= SETTLE_TICKS) {
					startHealth = player.getHealth();
					String problem = null;
					if (BY_WALKER) {
						PathWalkerClient.navigation().setDestination(goal);
					} else {
						problem = aotv.start(goal);
					}
					if (problem != null) {
						record(false, problem, aotv);
						phase = Phase.NEXT;
						return;
					}
					ticks = 0;
					phase = Phase.FLYING;
				} else if (++ticks > PLACE_TIMEOUT_TICKS) {
					record(false, "Couldn't put the player at the start", aotv);
					phase = Phase.NEXT;
				}
			}
			case FLYING -> {
				if (BY_WALKER && !PathWalkerClient.navigation().isActive() && !aotv.isActive()) {
					var navigation = PathWalkerClient.navigation();
					record(navigation.state() == com.pathwalker.navigation.NavigationController.State.ARRIVED, navigation.statusMessage(), aotv);
					phase = Phase.NEXT;
				} else if (!BY_WALKER && !aotv.isActive()) {
					float lost = startHealth - player.getHealth();
					if (aotv.succeeded() && lost > 0.01F) {
						record(false, String.format("Arrived, but lost %.1f health", lost), aotv);
					} else {
						record(aotv.succeeded(), aotv.result(), aotv);
					}
					phase = Phase.NEXT;
				} else if (++ticks > TRIP_TIMEOUT_TICKS) {
					aotv.stop("Timed out after " + TRIP_TIMEOUT_TICKS / 20 + " s");
					if (BY_WALKER) {
						PathWalkerClient.navigation().stop();
					}
				}
			}
			default -> {
			}
		}
	}

	private void record(boolean ok, String text, AotvTravel aotv) {
		Trip trip = trips.get(index);
		if (ok) {
			passed++;
		} else {
			failed++;
		}
		PathWalkerClient.LOGGER.info("[aotv-test] {} {} from {} to {}: {} ({})", ok ? "PASS" : "FAIL", trip.name(), start == null ? "?" : start.toShortString(),
			goal == null ? "?" : goal.toShortString(), text, aotv.summary());
	}

	/** x,y,z as given; x,z as the top of that column, where a player would stand. */
	private static BlockPos resolve(ServerLevel level, int[] place) {
		if (place.length >= 3) {
			return new BlockPos(place[0], place[1], place[2]);
		}
		level.getChunk(place[0] >> 4, place[1] >> 4);
		return new BlockPos(place[0], level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, place[0], place[1]), place[1]);
	}
}
