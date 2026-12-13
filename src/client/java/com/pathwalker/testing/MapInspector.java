package com.pathwalker.testing;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.pathwalker.PathWalkerClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;

/**
 * Development only. Looks around an imported island map without changing it: game time is frozen, the player is a spectator,
 * and it visits a list of viewpoints, taking a real in-game screenshot at each. The screenshots are what a person checks the
 * map's landmarks against before it's marked verified.
 */
public final class MapInspector {
	public record Viewpoint(String name, double x, double y, double z, float yaw, float pitch) {}

	/** Long enough for the chunks around a far teleport to arrive and be drawn. */
	private static final int SETTLE_TICKS = 80;
	/** Screenshots are written on another thread, so give the file a moment to appear. */
	private static final int SAVE_TICKS = 20;

	private final List<Viewpoint> viewpoints;
	private Set<Path> before = Set.of();
	private int index = -1;
	private int waited;
	private boolean finished;

	private MapInspector(List<Viewpoint> viewpoints) {
		this.viewpoints = viewpoints;
	}

	public static MapInspector load(Path file) throws IOException {
		List<Viewpoint> viewpoints = new ArrayList<>();
		JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
		for (JsonElement element : root.getAsJsonArray("viewpoints")) {
			JsonObject o = element.getAsJsonObject();
			var pos = o.getAsJsonArray("pos");
			viewpoints.add(new Viewpoint(o.get("name").getAsString(), pos.get(0).getAsDouble(), pos.get(1).getAsDouble(), pos.get(2).getAsDouble(),
				o.get("yaw").getAsFloat(), o.get("pitch").getAsFloat()));
		}
		return new MapInspector(viewpoints);
	}

	public boolean isFinished() {
		return finished;
	}

	public void tick(Minecraft client) {
		IntegratedServer server = client.getSingleplayerServer();
		if (finished || server == null || client.player == null) {
			return;
		}
		if (index < 0) {
			UUID id = client.player.getUUID();
			server.execute(() -> {
				// Frozen, nothing grows, burns, decays or moves, so looking around can't change the map.
				server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "tick freeze");
				ServerPlayer player = server.getPlayerList().getPlayer(id);
				if (player != null) {
					player.setGameMode(GameType.SPECTATOR);
				}
			});
			next(client);
			return;
		}
		Path shots = client.gameDirectory.toPath().resolve(Screenshot.SCREENSHOT_DIR);
		if (++waited == SETTLE_TICKS) {
			before = listShots(shots);
			// The game's own screenshot, exactly as F2 takes it. It names the file by time, so it's renamed once written.
			Screenshot.grab(client, false);
		} else if (waited == SETTLE_TICKS + SAVE_TICKS) {
			Viewpoint view = viewpoints.get(index);
			Set<Path> after = listShots(shots);
			after.removeAll(before);
			for (Path taken : after) {
				try {
					Files.move(taken, shots.resolve(view.name() + ".png"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
					PathWalkerClient.LOGGER.info("[inspect] saved {}", view.name());
				} catch (IOException e) {
					PathWalkerClient.LOGGER.warn("[inspect] couldn't rename screenshot for {}", view.name(), e);
				}
			}
			if (after.isEmpty()) {
				PathWalkerClient.LOGGER.warn("[inspect] no screenshot appeared for {}", view.name());
			}
		} else if (waited > SETTLE_TICKS + SAVE_TICKS) {
			next(client);
		}
	}

	private static Set<Path> listShots(Path dir) {
		Set<Path> files = new java.util.HashSet<>();
		if (Files.isDirectory(dir)) {
			try (var stream = Files.list(dir)) {
				stream.forEach(files::add);
			} catch (IOException e) {
				PathWalkerClient.LOGGER.warn("[inspect] couldn't list screenshots", e);
			}
		}
		return files;
	}

	private void next(Minecraft client) {
		index++;
		waited = 0;
		if (index >= viewpoints.size()) {
			finished = true;
			return;
		}
		Viewpoint view = viewpoints.get(index);
		IntegratedServer server = client.getSingleplayerServer();
		UUID id = client.player.getUUID();
		server.execute(() -> {
			ServerPlayer player = server.getPlayerList().getPlayer(id);
			if (player != null) {
				player.teleportTo(player.level(), view.x(), view.y(), view.z(), Set.of(), view.yaw(), view.pitch(), true);
			}
		});
	}
}
