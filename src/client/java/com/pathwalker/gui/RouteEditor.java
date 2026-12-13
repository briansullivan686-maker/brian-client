package com.pathwalker.gui;

import com.pathwalker.PathWalkerClient;
import com.pathwalker.navigation.FollowPath;
import com.pathwalker.navigation.NavigationController;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.CuboidGizmo;
import net.minecraft.gizmos.Gizmo;
import net.minecraft.gizmos.GizmoPrimitives;
import net.minecraft.gizmos.GizmoProperties;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Cleaning up a walking route by hand, so the route the player wanted can be set beside the one the planner made. After
 * /pathfind walk x y z has drawn a route, /pathfind edit puts a box on every corner of it (the corners the node style draws
 * its line through). Looking at a box and pressing the delete key takes that corner out; pressing the add key puts a new
 * corner on the block looked at, joined into the line where it lengthens it least; the undo key takes back the last change.
 * The planner's own line stays drawn, grey and thin, underneath. /pathfind save writes both lines to a file in the game
 * folder (route-edits/), with the full route they came from, and /pathfind clear ends the editing. Nothing is walked:
 * the file is for working out what the planner should have done.
 */
public final class RouteEditor {
	private static final double AIM_RANGE = 96.0;
	/** Boxes are this much bigger to aim at than to look at, so a small box far off can still be picked. */
	private static final double AIM_SLACK = 0.2;
	private static final int PLANNED_COLOR = 0x9AA0A6;
	private static final int AIMED_COLOR = 0xFFD166;
	private static final int ADDED_COLOR = 0x53F58B;
	private static final int MAX_UNDO = 200;

	private static boolean editing;
	private static FollowPath source;
	private static BlockPos goal;
	private static List<Vec3> planned = List.of();
	private static List<Vec3> nodes = new ArrayList<>();
	/** Corners put in by hand, so they are drawn in their own colour and listed apart in the file. */
	private static List<Vec3> added = new ArrayList<>();
	private static final Deque<Snapshot> undo = new ArrayDeque<>();
	private static int aimed = -1;
	private static int deletions;
	private static Path lastSaved;

	private RouteEditor() {
	}

	public static boolean editing() {
		return editing;
	}

	/** The edited line's corners, the start first. */
	public static List<Vec3> nodes() {
		return List.copyOf(nodes);
	}

	/** Which corner the crosshair is on, or -1. */
	public static int aimed() {
		return aimed;
	}

	/** Starts editing the walking route on show. Returns what went wrong, or null. */
	public static String begin(NavigationController navigation) {
		FollowPath path = navigation.path();
		if (path == null || path.size() < 2) {
			return "No walking route on show: /pathfind walk x y z first";
		}
		if (navigation.isActive()) {
			navigation.pause();
		}
		source = path;
		goal = navigation.destination();
		List<Vec3> corners = new ArrayList<>();
		corners.add(path.point(0));
		for (RouteNodes.Node node : RouteNodes.of(path)) {
			corners.add(node.position());
		}
		planned = List.copyOf(corners);
		nodes = new ArrayList<>(corners);
		added = new ArrayList<>();
		undo.clear();
		aimed = -1;
		deletions = 0;
		editing = true;
		return null;
	}

	public static void end() {
		editing = false;
		source = null;
		planned = List.of();
		nodes = new ArrayList<>();
		added = new ArrayList<>();
		undo.clear();
		aimed = -1;
	}

	/** Once a tick: which box the crosshair is on. */
	public static void tick(Minecraft minecraft) {
		LocalPlayer player = minecraft.player;
		if (!editing || player == null) {
			aimed = -1;
			return;
		}
		Vec3 eye = player.getEyePosition();
		Vec3 far = eye.add(player.getViewVector(1.0F).scale(AIM_RANGE));
		double half = size() / 2.0 + AIM_SLACK;
		int best = -1;
		double bestDistance = Double.MAX_VALUE;
		// The first and last corners are where the route starts and ends: those stay.
		for (int i = 1; i < nodes.size() - 1; i++) {
			Vec3 at = nodes.get(i);
			AABB box = new AABB(at.x - half, at.y - AIM_SLACK, at.z - half, at.x + half, at.y + size() + AIM_SLACK, at.z + half);
			Optional<Vec3> hit = box.contains(eye) ? Optional.of(eye) : box.clip(eye, far);
			if (hit.isPresent()) {
				double distance = hit.get().distanceToSqr(eye);
				if (distance < bestDistance) {
					bestDistance = distance;
					best = i;
				}
			}
		}
		aimed = best;
	}

	public static String deleteAimed() {
		if (!editing) {
			return null;
		}
		if (aimed < 0) {
			return "Look at a box to delete it";
		}
		remember();
		Vec3 gone = nodes.remove(aimed);
		// Taking out a node put in by hand is taking back the addition, not deleting one of the planner's.
		if (!added.remove(gone)) {
			deletions++;
		}
		aimed = -1;
		return String.format(Locale.ROOT, "Deleted the node at %.1f %.1f %.1f", gone.x, gone.y, gone.z);
	}

	/** Adds a corner on top of the block the crosshair is on, joined in where it makes the line the least longer. */
	public static String addAtCrosshair(Minecraft minecraft) {
		if (!editing || minecraft.player == null || minecraft.level == null) {
			return null;
		}
		HitResult hit = minecraft.player.pick(AIM_RANGE, 1.0F, false);
		if (!(hit instanceof BlockHitResult blockHit) || hit.getType() != HitResult.Type.BLOCK) {
			return "Look at the ground where the new node goes";
		}
		BlockPos block = blockHit.getBlockPos();
		VoxelShape shape = minecraft.level.getBlockState(block).getCollisionShape(minecraft.level, block);
		double top = block.getY() + (shape.isEmpty() ? 0.0 : shape.max(net.minecraft.core.Direction.Axis.Y));
		Vec3 at = new Vec3(block.getX() + 0.5, top, block.getZ() + 0.5);
		int insertAt = 1;
		double cheapest = Double.MAX_VALUE;
		for (int i = 0; i + 1 < nodes.size(); i++) {
			Vec3 a = nodes.get(i);
			Vec3 b = nodes.get(i + 1);
			double longer = a.distanceTo(at) + at.distanceTo(b) - a.distanceTo(b);
			if (longer < cheapest) {
				cheapest = longer;
				insertAt = i + 1;
			}
		}
		remember();
		nodes.add(insertAt, at);
		added.add(at);
		return String.format(Locale.ROOT, "Added a node at %d %.1f %d", block.getX(), top, block.getZ());
	}

	public static String undo() {
		if (!editing) {
			return null;
		}
		Snapshot last = undo.pollLast();
		if (last == null) {
			return "Nothing to undo";
		}
		nodes = last.nodes();
		added = last.added();
		deletions = last.deletions();
		aimed = -1;
		return "Undone";
	}

	/** The route as it was before a change, for undo. */
	private record Snapshot(List<Vec3> nodes, List<Vec3> added, int deletions) {
	}

	private static void remember() {
		undo.addLast(new Snapshot(new ArrayList<>(nodes), new ArrayList<>(added), deletions));
		while (undo.size() > MAX_UNDO) {
			undo.pollFirst();
		}
	}

	/** Writes the planner's line, the edited line and the route they came from to route-edits/ in the game folder. */
	public static Path save(Minecraft minecraft, String note) throws IOException {
		if (!editing) {
			return null;
		}
		Path folder = FabricLoader.getInstance().getGameDir().resolve("route-edits");
		Files.createDirectories(folder);
		Path file = folder.resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".json");
		StringBuilder json = new StringBuilder("{\n");
		json.append("  \"note\": ").append(quote(note == null ? "" : note)).append(",\n");
		json.append("  \"dimension\": ").append(quote(minecraft.level == null ? "" : minecraft.level.dimension().identifier().toString())).append(",\n");
		json.append("  \"goal\": ").append(goal == null ? "null" : String.format(Locale.ROOT, "[%d, %d, %d]", goal.getX(), goal.getY(), goal.getZ())).append(",\n");
		json.append("  \"deletions\": ").append(deletions).append(",\n");
		json.append("  \"planned\": ").append(points(planned)).append(",\n");
		json.append("  \"edited\": ").append(points(nodes)).append(",\n");
		json.append("  \"added\": ").append(points(added)).append(",\n");
		List<Vec3> removed = new ArrayList<>(planned);
		removed.removeAll(nodes);
		json.append("  \"removed\": ").append(points(removed)).append(",\n");
		json.append("  \"route\": [");
		for (int i = 0; source != null && i < source.size(); i++) {
			Vec3 p = source.point(i);
			String type = i + 1 < source.size() ? source.segmentType(i).name() : "END";
			json.append(i == 0 ? "\n    " : ",\n    ").append(String.format(Locale.ROOT, "[%.2f, %.2f, %.2f, \"%s\"]", p.x, p.y, p.z, type));
		}
		json.append("\n  ]\n}\n");
		Files.writeString(file, json, StandardCharsets.UTF_8);
		lastSaved = file;
		PathWalkerClient.LOGGER.info("[route-edit] saved {}: {} planned corners, {} edited, {} added, {} deleted", file, planned.size(), nodes.size(), added.size(), deletions);
		return file;
	}

	private static String points(List<Vec3> list) {
		StringBuilder out = new StringBuilder("[");
		for (int i = 0; i < list.size(); i++) {
			Vec3 p = list.get(i);
			out.append(i == 0 ? "" : ", ").append(String.format(Locale.ROOT, "[%.2f, %.2f, %.2f]", p.x, p.y, p.z));
		}
		return out.append(']').toString();
	}

	private static String quote(String text) {
		return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
	}

	private static double size() {
		return PathWalkerClient.navigation().config().visuals.nodeSize;
	}

	/** Draws the planner's line and the edited one, every frame while editing (PathRenderer). Returns false when not editing. */
	static boolean extract(Minecraft minecraft) {
		if (!editing || minecraft.player == null || minecraft.gui.hud.isHidden()) {
			return editing;
		}
		var style = PathWalkerClient.navigation().config().visuals;
		try (var collection = minecraft.levelExtractor.collectPerFrameMainThreadGizmos()) {
			GizmoProperties shown = Gizmos.addGizmo(new EditFrame(planned, List.copyOf(nodes), List.copyOf(added), aimed, style.nodeColor, style.nodeLineWidth, style.nodeSize));
			if (style.throughBlocks) {
				shown.setAlwaysOnTop();
			}
		}
		return true;
	}

	private record EditFrame(List<Vec3> planned, List<Vec3> nodes, List<Vec3> added, int aimed, int color, float width, double size) implements Gizmo {
		@Override
		public void emit(GizmoPrimitives g, float alpha) {
			double half = size / 2.0;
			for (int i = 1; i < planned.size(); i++) {
				g.addLine(planned.get(i - 1).add(0, half, 0), planned.get(i).add(0, half, 0), argb(PLANNED_COLOR, 0.45 * alpha), Math.max(1.0F, width * 0.6F));
			}
			for (int i = 0; i < nodes.size(); i++) {
				Vec3 at = nodes.get(i);
				if (i > 0) {
					g.addLine(nodes.get(i - 1).add(0, half, 0), at.add(0, half, 0), argb(color, 0.95 * alpha), width);
				}
				boolean isAimed = i == aimed;
				int boxColor = isAimed ? AIMED_COLOR : added.contains(at) ? ADDED_COLOR : color;
				double grow = isAimed ? 0.1 : 0.0;
				AABB box = new AABB(at.x - half - grow, at.y - grow, at.z - half - grow, at.x + half + grow, at.y + size + grow, at.z + half + grow);
				new CuboidGizmo(box, GizmoStyle.strokeAndFill(argb(boxColor, 0.95 * alpha), isAimed ? width * 1.5F : width, argb(boxColor, (isAimed ? 0.4 : 0.22) * alpha)), false).emit(g, alpha);
			}
		}
	}

	private static int argb(int rgb, double alpha) {
		return (Math.clamp((int) (alpha * 254), 1, 254) << 24) | (rgb & 0xFFFFFF);
	}

	/** The keys, on screen while editing (top middle). */
	public static void extractHud(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
		Minecraft minecraft = Minecraft.getInstance();
		if (!editing || minecraft.player == null || minecraft.gui.hud.isHidden()) {
			return;
		}
		List<String> lines = new ArrayList<>();
		lines.add(String.format(Locale.ROOT, "Editing the route: %d nodes (%d of the planner's, %d added, %d deleted)",
			nodes.size(), nodes.size() - added.size(), added.size(), deletions));
		lines.add(key(PathWalkerClient.editDeleteKey()) + ": delete the node you look at   " + key(PathWalkerClient.editAddKey()) + ": add one where you look   "
			+ key(PathWalkerClient.editUndoKey()) + ": undo");
		lines.add(lastSaved == null ? "/pathfind save [note] saves it, /pathfind clear stops" : "Saved " + lastSaved.getFileName() + "   /pathfind clear stops");
		int width = 0;
		for (String line : lines) {
			width = Math.max(width, minecraft.font.width(line));
		}
		int x = (minecraft.getWindow().getGuiScaledWidth() - width) / 2;
		int y = 4;
		int lineHeight = minecraft.font.lineHeight + 1;
		graphics.fill(x - 3, y - 2, x + width + 3, y + lines.size() * lineHeight + 1, 0x90000000);
		for (String line : lines) {
			graphics.text(minecraft.font, line, x, y, 0xFFFFFFFF, true);
			y += lineHeight;
		}
	}

	private static String key(net.minecraft.client.KeyMapping mapping) {
		return mapping == null ? "?" : mapping.getTranslatedKeyMessage().getString();
	}
}
