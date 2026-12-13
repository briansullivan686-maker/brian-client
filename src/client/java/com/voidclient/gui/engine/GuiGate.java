package com.voidclient.gui.engine;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;

/**
 * Where the GUI engine may click on its own. With "Run on any server" on (the default since 2026-12-13, the user: "make it
 * so it works everywhere") that is anywhere the player is in a world. With it off: in single-player (the game's own
 * integrated server) and on private servers the user has listed (localhost by default, which is where SkyBlockLab runs);
 * anywhere else it refuses, and some public networks are refused even if someone lists them.
 */
public final class GuiGate {
	/** Never allowed, whatever the list says: public networks where automated clicking is not ours to do. */
	private static final Set<String> NEVER = Set.of("hypixel.net", "hypixel.io", "minemen.club", "mineplex.com", "cubecraft.net", "2b2t.org");
	private static volatile Set<String> allowed = Set.of("localhost", "127.0.0.1", "::1", "[::1]");
	/** "Run on any server", from the Void menu's GUI Lab page. */
	private static volatile boolean anywhere = true;

	public record Decision(boolean allowed, String why) {
	}

	private GuiGate() {
	}

	/** Sets the private servers allowed (host names or addresses, port optional), from the Void menu's GUI Lab page. */
	public static void allowList(Collection<String> hosts) {
		Set<String> set = new LinkedHashSet<>();
		for (String host : hosts) {
			String h = hostOf(host);
			if (!h.isEmpty()) {
				set.add(h);
			}
		}
		allowed = Set.copyOf(set);
	}

	public static Set<String> allowList() {
		return allowed;
	}

	/** On: the engine runs on any server. Off: single-player and the allow list only. */
	public static void anywhere(boolean on) {
		anywhere = on;
	}

	public static boolean anywhere() {
		return anywhere;
	}

	/** The gate for the game as it is now. */
	public static Decision now(Minecraft client) {
		if (client.player == null || client.level == null) {
			return new Decision(false, "not in a world");
		}
		ServerData server = client.getCurrentServer();
		return decide(client.hasSingleplayerServer(), server == null ? null : server.ip, server != null && server.isRealm());
	}

	/** The rule itself, apart from the game, so the suite can check it with made-up addresses. */
	public static Decision decide(boolean singleplayer, String address, boolean realm) {
		return decide(anywhere, singleplayer, address, realm);
	}

	public static Decision decide(boolean anywhere, boolean singleplayer, String address, boolean realm) {
		if (singleplayer) {
			return new Decision(true, "single-player");
		}
		if (anywhere) {
			return new Decision(true, (realm ? "a Realm" : address == null || address.isBlank() ? "this server" : hostOf(address)) + ": Run on any server is on");
		}
		if (realm) {
			return new Decision(false, "Realms are not allowed");
		}
		if (address == null || address.isBlank()) {
			return new Decision(false, "unknown server");
		}
		String host = hostOf(address);
		for (String never : NEVER) {
			if (host.equals(never) || host.endsWith("." + never)) {
				return new Decision(false, host + " is a public server: never allowed");
			}
		}
		if (allowed.contains(host)) {
			return new Decision(true, "private server " + host + " is on the allow list");
		}
		return new Decision(false, host + " is not on the allow list");
	}

	/** "Play.Example.org:25565" to "play.example.org"; "[::1]:25565" to "::1". */
	static String hostOf(String address) {
		String a = address.trim().toLowerCase(Locale.ROOT);
		if (a.startsWith("[")) {
			int end = a.indexOf(']');
			return end > 0 ? a.substring(1, end) : a;
		}
		int colon = a.indexOf(':');
		if (colon >= 0 && a.indexOf(':', colon + 1) < 0) {
			a = a.substring(0, colon);
		}
		while (a.endsWith(".")) {
			a = a.substring(0, a.length() - 1);
		}
		return a;
	}
}
