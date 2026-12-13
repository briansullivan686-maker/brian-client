package com.pathwalker.testing;

import com.pathwalker.PathWalkerClient;
import net.minecraft.client.Minecraft;

/**
 * Route suites on the local SkyBlockLab server (PATHWALKER_REMOTE=1) instead of singleplayer. A suite there has no
 * integrated server to teleport the player or give effects, so it asks the server, with SkyBlockLab's admin commands
 * (`/sbl`, the account must hold SkyBlockLab's admin role). Only a server on this computer is allowed: the connection must
 * come from a loopback address, so no public server (hypixel.net above all) is ever driven by a suite.
 *
 * The God Potion here is the singleplayer one, vanilla Speed VIII and Jump Boost IV, given by SkyBlockLab as the test effect
 * {@link #POTION} (an entry in its runtime entities.json with only those two vanilla effects), so a server leg moves as the
 * same leg in singleplayer does.
 */
public final class RemoteLab {
	public static final boolean ASKED = "1".equals(System.getenv("PATHWALKER_REMOTE"));
	/** SkyBlockLab's test effect: vanilla Speed VIII and Jump Boost IV, no SkyBlockLab stats. */
	static final String POTION = System.getenv().getOrDefault("PATHWALKER_REMOTE_POTION", "pw_god_potion");

	private RemoteLab() {
	}

	/** Whether this game is in a multiplayer world on this computer, and suites were asked to run there. */
	public static boolean connected(Minecraft minecraft) {
		if (!ASKED || minecraft.getSingleplayerServer() != null || minecraft.getConnection() == null) {
			return false;
		}
		var connection = minecraft.getConnection().getConnection();
		if (connection.isMemoryConnection()) {
			return false;
		}
		return connection.getRemoteAddress() instanceof java.net.InetSocketAddress address && address.getAddress() != null
			&& address.getAddress().isLoopbackAddress();
	}

	/** Sends one server command (without the slash), logged so a run's log shows every one. */
	static void command(Minecraft minecraft, String command) {
		if (!connected(minecraft)) {
			PathWalkerClient.LOGGER.warn("[remote] not sent (not on the local server): {}", command);
			return;
		}
		PathWalkerClient.LOGGER.info("[remote] /{}", command);
		minecraft.getConnection().sendCommand(command);
	}

	/**
	 * Sets the player up for a leg and moves them to its start. Only what is needed is sent, as commands count towards the
	 * server's chat spam limit (about ten in quick succession kick the account; 2026-12-12 it was kicked after the fourth
	 * set-up of four commands in six seconds).
	 */
	static void setUp(Minecraft minecraft, double x, double y, double z, float yaw, boolean enhanced) {
		var player = minecraft.player;
		String me = player.getName().getString();
		boolean potion = player.hasEffect(net.minecraft.world.effect.MobEffects.SPEED);
		if (potion != enhanced) {
			command(minecraft, enhanced ? "sbl effect give " + me + " " + POTION : "sbl effect clear " + me);
		}
		if (player.getHealth() < player.getMaxHealth()) {
			command(minecraft, "sbl player " + me + " heal");
		}
		command(minecraft, String.format(java.util.Locale.ROOT, "sbl player %s tp %.3f %.3f %.3f %.1f 12", me, x, y, z, yaw));
	}

	/** Takes the test effects off again at the end of a suite. */
	static void tearDown(Minecraft minecraft) {
		if (minecraft.player != null) {
			command(minecraft, "sbl effect clear " + minecraft.player.getName().getString());
		}
	}
}
