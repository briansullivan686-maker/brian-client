package com.pathwalker.gui;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.movement.MovementController;
import com.pathwalker.movement.MovementProfile;
import com.pathwalker.navigation.FollowPath;
import com.pathwalker.navigation.NavigationController;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;

/**
 * Shows live speed, capabilities, route, controller and recovery status while a trip runs. For development only: in a
 * player's game the Right Shift menu's trip status HUD (com.brian.pathwalker.module.impl.TravelHud) shows the trip
 * instead, and this is never drawn. In a development game (the test runs) it is drawn at the top right, clear of that HUD.
 */
public final class DebugOverlay {
	/** A development game: runClient and the test scripts, never a player's game. */
	/** PATHWALKER_DEBUG_OVERLAY=0 leaves it out of a test game too: a recording made to show what a player sees. */
	public static final boolean FOR_DEVELOPMENT = net.fabricmc.loader.api.FabricLoader.getInstance().isDevelopmentEnvironment()
		&& !"0".equals(System.getenv("PATHWALKER_DEBUG_OVERLAY"));
	private static final int TEXT_COLOR = 0xFFFFFFFF;
	private static final int BACKGROUND_COLOR = 0x90000000;
	private static final int MAX_EFFECTS_SHOWN = 3;

	private DebugOverlay() {
	}

	public static void extract(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
		Minecraft minecraft = Minecraft.getInstance();
		NavigationController navigation = PathWalkerClient.navigation();
		LocalPlayer player = minecraft.player;
		if (!FOR_DEVELOPMENT || player == null || navigation == null || !navigation.config().showDebugOverlay || navigation.state() == NavigationController.State.IDLE) {
			return;
		}
		List<String> lines = buildLines(navigation, player);
		int width = 0;
		for (String line : lines) {
			width = Math.max(width, minecraft.font.width(line));
		}
		int x = minecraft.getWindow().getGuiScaledWidth() - width - 4;
		int y = 4;
		int lineHeight = minecraft.font.lineHeight + 1;
		graphics.fill(x - 2, y - 2, x + width + 2, y + lines.size() * lineHeight + 1, BACKGROUND_COLOR);
		for (String line : lines) {
			graphics.text(minecraft.font, line, x, y, TEXT_COLOR, true);
			y += lineHeight;
		}
	}

	private static List<String> buildLines(NavigationController navigation, LocalPlayer player) {
		List<String> lines = new ArrayList<>();
		MovementController movement = navigation.movement();
		MovementProfile profile = movement.profile();
		Vec3 velocity = player.getDeltaMovement();
		lines.add(com.pathwalker.PathWalkerClient.NAME + ": " + navigation.statusMessage());
		lines.add("Mode: " + movement.mode() + "   Recovery: " + navigation.recovery().status());
		lines.add(String.format("Speed %.2f b/s  (1s avg %.2f, peak %.2f)", navigation.measuredSpeed(), navigation.recentMeasuredSpeed(), navigation.maxSpeed()));
		lines.add(String.format("Velocity %.3f, %.3f, %.3f", velocity.x, velocity.y, velocity.z));
		if (profile != null) {
			lines.add(String.format("Move attr %.3f  top run %.1f b/s  hop %.1f b/s", profile.walkSpeed, profile.steadyMovePerTick() * 20.0, profile.hopSpeedPerTick() * 20.0));
			lines.add(String.format("Jump power %.2f  rise %.2f  gap %.1f  safe fall %s", profile.jumpPower(), profile.jumpApex(), profile.jumpReach(0.0, profile.steadyMovePerTick()) + profile.width, safeFallText(profile)));
			lines.add("Modifiers: " + effectsText(profile));
		}
		FollowPath path = navigation.path();
		FollowPath.Projection projection = navigation.projection();
		if (path != null && projection != null) {
			int segment = projection.segment();
			String next = segment + 1 < path.size() - 1 ? path.segmentType(segment + 1).toString() : "end";
			lines.add(String.format("Segment %d/%d %s, next %s", segment + 1, path.size() - 1, path.segmentType(segment), next));
			// Height is where floors get confused, so show the section's ends, the route's height here and the player's own.
			lines.add(String.format("Elevation: section %.1f -> %.1f  route here %.1f  player %.1f  search peak %d nodes", path.point(segment).y,
				path.point(Math.min(segment + 1, path.size() - 1)).y, path.pointAtDistance(projection.distance()).y, player.getY(), navigation.peakSearchNodes()));
			double eta = navigation.estimatedSecondsRemaining();
			String etaText = eta < 0.0 ? "?" : String.format("%s%.1fs", path.isComplete() ? "" : "at least ", eta);
			lines.add(String.format("Remaining %.1f blocks  ETA %s  off path %.2f", path.length() - projection.distance(), etaText, projection.lateral()));
		}
		String controller = navigation.config().useMpc ? "MPC" : "Pursuit";
		lines.add(controller + ": " + movement.activePlan() + String.format(" (%d tried, %.1fms)", movement.candidatesEvaluated(), movement.meanPlanMillis()));
		lines.add(String.format("Prediction error %.4f, mean %.4f, 10-tick %.3f", movement.lastPredictionError(), movement.meanPredictionError(), movement.meanLongRangeError()));
		lines.add(String.format("Calibration ground x%.3f air x%.3f  server corrections %d", movement.calibrator().groundScale(), movement.calibrator().airScale(), movement.serverCorrections()));
		lines.add(String.format("Time %.1fs  replans %d  collisions %d  missed jumps %d  stops %d",
			navigation.tripTicks() / 20.0, navigation.replans(), navigation.collisions(), navigation.recovery().missedJumps(), navigation.stops()));
		return lines;
	}

	private static String safeFallText(MovementProfile profile) {
		return Double.isInfinite(profile.safeFallDistance) ? "any" : String.format("%.0f", profile.safeFallDistance);
	}

	private static String effectsText(MovementProfile profile) {
		if (profile.activeEffects.isEmpty()) {
			return "none";
		}
		if (profile.activeEffects.size() <= MAX_EFFECTS_SHOWN) {
			return String.join(", ", profile.activeEffects);
		}
		return String.join(", ", profile.activeEffects.subList(0, MAX_EFFECTS_SHOWN)) + " +" + (profile.activeEffects.size() - MAX_EFFECTS_SHOWN);
	}
}
