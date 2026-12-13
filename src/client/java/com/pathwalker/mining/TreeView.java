package com.pathwalker.mining;

import com.pathwalker.PathWalkerClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.Gizmo;
import net.minecraft.gizmos.GizmoPrimitives;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.TextGizmo;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * The Tree Overlay and your list of trees to use.
 *
 * <p>Shift + right-click a log adds its tree to the list, or takes it off. Trees on the list glow in the overlay colour,
 * seen through blocks, with their list number over them; a listed tree that is chopped down shows as a small glowing
 * block at its foot, "#3 growing", until it is back. Other standing trees (logs joined to each other with leaves
 * against them, on the ground: not log fences or walls) are shaded faintly, so you can see what there is to add.
 *
 * <p>The list is kept per server (or single-player world) and dimension, in config/void-trees.txt, and stays when the
 * game is closed. A tree is known by its lowest log, so it is the same tree when it grows back.
 */
public final class TreeView {
	private static final int DOWN = 40;
	private static final int UP = 24;
	private static final int MOST_LOGS = 80;
	private static final int OTHER = 0xE8F0E8;

	private static volatile boolean on;
	private static volatile boolean numbers = true;
	private static volatile boolean others = true;
	private static volatile boolean through = true;
	private static volatile int reach = 32;
	private static volatile int color = 0x7CF29A;
	/** Tests only: trees shaded at least this far round (the overview from high up). */
	public static volatile int testReach;
	/** Foraging is on: the trees are looked for even with the overlay off (it is only drawn when on). */
	public static volatile boolean needed;
	private static volatile List<Tree> trees = List.of();
	private static volatile List<long[]> growing = List.of();
	/** Place (server or world, and dimension) to its list: lowest log to {number, logs}. */
	private static final Map<String, LinkedHashMap<Long, int[]>> LISTS = new LinkedHashMap<>();
	private static boolean loaded;
	private static int ticks;
	private static long lastClick;

	/** A tree in view: its lowest log, its list number (0: not listed), its logs, where its label goes, its outside and its glow. */
	public record Tree(long foot, int number, long[] logs, Vec3 top, float[] surface, float[] halo) {
		public boolean listed() {
			return number > 0;
		}
	}

	private TreeView() {
	}

	public static void register() {
		LevelExtractionEvents.END_EXTRACTION.register(context -> extract());
		UseBlockCallback.EVENT.register((player, level, hand, hit) -> {
			if (!on || !level.isClientSide() || !player.isShiftKeyDown() || !level.getBlockState(hit.getBlockPos()).is(BlockTags.LOGS)) {
				return InteractionResult.PASS;
			}
			// Taken here and not sent on: the click only changes the list.
			if (hand == InteractionHand.MAIN_HAND && System.currentTimeMillis() - lastClick > 250) {
				lastClick = System.currentTimeMillis();
				toggle(level, hit.getBlockPos());
			}
			return InteractionResult.FAIL;
		});
	}

	/** Set from the Tree Overlay module every tick. */
	public static void settings(boolean enabled, boolean showNumbers, boolean showOthers, boolean seeThrough, int range, int rgb) {
		on = enabled;
		numbers = showNumbers;
		others = showOthers;
		through = seeThrough;
		reach = Math.max(range, testReach);
		color = rgb & 0xFFFFFF;
	}

	public static List<Tree> trees() {
		return trees;
	}

	/** The trees on the list here: {number, x, y, z, logs} each, in the order they were added. */
	public static List<int[]> listHere() {
		List<int[]> out = new ArrayList<>();
		for (Map.Entry<Long, int[]> e : list(place()).entrySet()) {
			long foot = e.getKey();
			out.add(new int[] {e.getValue()[0], BlockPos.getX(foot), BlockPos.getY(foot), BlockPos.getZ(foot), e.getValue()[1]});
		}
		return out;
	}

	/** Empties the list for the place you are in. */
	public static void clearHere() {
		LinkedHashMap<Long, int[]> list = list(place());
		int had = list.size();
		list.clear();
		save();
		ticks = 0;
		say("Tree list cleared here (" + had + " trees).");
	}

	/** Adds the tree the log is part of to the list, or takes it off. */
	public static void toggle(Level level, BlockPos log) {
		long[] group = group(level, log);
		if (group.length == 0) {
			return;
		}
		long foot = foot(group);
		LinkedHashMap<Long, int[]> list = list(place());
		// Listed spots that are logs of this same tree other than its foot: the tree listed while it was growing back (only
		// its top there), so known by a log higher up. They are this tree: replaced when it is added, removed with it.
		List<Integer> parts = new ArrayList<>();
		for (long key : group) {
			if (key != foot && list.containsKey(key)) {
				parts.add(list.remove(key)[0]);
			}
		}
		String replaced = parts.isEmpty() ? "" : ", replacing " + parts.stream().map(p -> "#" + p).collect(java.util.stream.Collectors.joining(", "));
		int[] had = list.remove(foot);
		if (had != null) {
			say("Tree #" + had[0] + " taken off the list" + (parts.isEmpty() ? "" : " with " + replaced.substring(12)) + " (" + list.size() + " left).");
		} else {
			int number = list.values().stream().mapToInt(v -> v[0]).max().orElse(0) + 1;
			list.put(foot, new int[] {number, group.length});
			say("Tree #" + number + " added: " + group.length + " logs, at " + BlockPos.getX(foot) + " " + BlockPos.getY(foot) + " "
				+ BlockPos.getZ(foot) + replaced + " (" + list.size() + " on the list).");
		}
		save();
		ticks = 0;
	}

	/** Looks round at the next tick. */
	public static void scanNow() {
		ticks = 0;
	}

	/** Looks round twice a second while on. */
	public static void tick(Minecraft mc) {
		if (!on && !needed || mc.player == null || mc.level == null) {
			trees = List.of();
			growing = List.of();
			return;
		}
		if (ticks++ % 10 != 0) {
			return;
		}
		scan(mc.level, mc.player.blockPosition(), needed ? Math.max(reach, 32) : reach);
	}

	private static void scan(ClientLevel level, BlockPos centre, int range) {
		LinkedHashMap<Long, int[]> list = list(place());
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		Set<Long> logs = new HashSet<>();
		for (int x = centre.getX() - range; x <= centre.getX() + range; x++) {
			for (int z = centre.getZ() - range; z <= centre.getZ() + range; z++) {
				// From the top of the column (or a little over the player) down: 24 blocks under the top at least, so trees
				// far below are found when looking down from high up, and 40 under the player.
				int maxY = Math.min(level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z), centre.getY() + UP);
				int minY = Math.max(level.getMinY(), Math.min(maxY - 24, centre.getY() - DOWN));
				for (int y = minY; y <= maxY; y++) {
					if (level.getBlockState(at.set(x, y, z)).is(BlockTags.LOGS)) {
						logs.add(at.asLong());
					}
				}
			}
		}
		// Listed trees are found wherever their logs are, even out of the column ranges above.
		for (long foot : list.keySet()) {
			if (BlockPos.of(foot).closerThan(centre, range + 8) && level.getBlockState(BlockPos.of(foot)).is(BlockTags.LOGS)) {
				for (long key : group(level, BlockPos.of(foot))) {
					logs.add(key);
				}
			}
		}
		Set<Long> seen = new HashSet<>();
		Set<Long> standingFeet = new HashSet<>();
		Set<Long> standingLogs = new HashSet<>();
		List<Tree> found = new ArrayList<>();
		for (long start : logs) {
			if (!seen.add(start)) {
				continue;
			}
			List<Long> group = new ArrayList<>();
			ArrayDeque<Long> open = new ArrayDeque<>();
			open.add(start);
			while (!open.isEmpty()) {
				long key = open.poll();
				group.add(key);
				int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
				for (int dx = -1; dx <= 1; dx++) {
					for (int dy = -1; dy <= 1; dy++) {
						for (int dz = -1; dz <= 1; dz++) {
							long next = BlockPos.asLong(x + dx, y + dy, z + dz);
							if (logs.contains(next) && seen.add(next)) {
								open.add(next);
							}
						}
					}
				}
			}
			long[] keys = group.stream().mapToLong(Long::longValue).toArray();
			long foot = foot(keys);
			int[] entry = list.get(foot);
			if (entry == null && (group.size() > MOST_LOGS || !standing(level, group))) {
				continue;
			}
			standingFeet.add(foot);
			for (long key : keys) {
				standingLogs.add(key);
			}
			int top = Integer.MIN_VALUE;
			double sx = 0, sz = 0;
			for (long key : keys) {
				top = Math.max(top, BlockPos.getY(key));
				sx += BlockPos.getX(key);
				sz += BlockPos.getZ(key);
			}
			found.add(new Tree(foot, entry == null ? 0 : entry[0], keys, new Vec3(sx / keys.length + 0.5, top + 2.2, sz / keys.length + 0.5),
				surface(keys, 0.003F), entry == null ? new float[0] : surface(keys, 0.07F)));
		}
		// Listed trees not standing now (chopped, growing back), where the ground there is loaded.
		List<long[]> gone = new ArrayList<>();
		for (Map.Entry<Long, int[]> e : list.entrySet()) {
			BlockPos foot = BlockPos.of(e.getKey());
			if (!standingFeet.contains(e.getKey()) && !standingLogs.contains(e.getKey()) && foot.closerThan(centre, range + 8) && level.isLoaded(foot)) {
				gone.add(new long[] {e.getKey(), e.getValue()[0]});
			}
		}
		trees = List.copyOf(found);
		growing = List.copyOf(gone);
	}

	/** The logs joined to this one, corners too (at most MOST_LOGS): its tree. */
	private static long[] group(Level level, BlockPos log) {
		if (!level.getBlockState(log).is(BlockTags.LOGS)) {
			return new long[0];
		}
		Set<Long> seen = new HashSet<>();
		ArrayDeque<BlockPos> open = new ArrayDeque<>();
		open.add(log.immutable());
		seen.add(log.asLong());
		while (!open.isEmpty() && seen.size() < MOST_LOGS * 2) {
			BlockPos at = open.poll();
			for (int dx = -1; dx <= 1; dx++) {
				for (int dy = -1; dy <= 1; dy++) {
					for (int dz = -1; dz <= 1; dz++) {
						BlockPos next = at.offset(dx, dy, dz);
						if (!seen.contains(next.asLong()) && level.getBlockState(next).is(BlockTags.LOGS)) {
							seen.add(next.asLong());
							open.add(next);
						}
					}
				}
			}
		}
		return seen.stream().mapToLong(Long::longValue).toArray();
	}

	/** The lowest log (then the most north-west): stays the same when the tree grows back. */
	private static long foot(long[] group) {
		long best = group[0];
		for (long key : group) {
			int y = BlockPos.getY(key), by = BlockPos.getY(best);
			if (y < by || y == by && (BlockPos.getX(key) < BlockPos.getX(best)
				|| BlockPos.getX(key) == BlockPos.getX(best) && BlockPos.getZ(key) < BlockPos.getZ(best))) {
				best = key;
			}
		}
		return best;
	}

	/** Leaves against it and ground under its lowest logs. */
	private static boolean standing(ClientLevel level, List<Long> group) {
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		boolean leaves = false;
		boolean ground = false;
		int lowest = group.stream().mapToInt(BlockPos::getY).min().orElse(0);
		for (long key : group) {
			int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
			if (!leaves) {
				for (int[] d : new int[][] {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, 0, 1}, {0, 0, -1}}) {
					if (level.getBlockState(at.set(x + d[0], y + d[1], z + d[2])).is(BlockTags.LEAVES)) {
						leaves = true;
						break;
					}
				}
			}
			if (!ground && y == lowest && isGround(level.getBlockState(at.set(x, y - 1, z)))) {
				ground = true;
			}
			if (leaves && ground) {
				return true;
			}
		}
		return false;
	}

	private static boolean isGround(BlockState state) {
		return state.is(BlockTags.DIRT) || state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.PODZOL) || state.is(Blocks.MYCELIUM)
			|| state.is(Blocks.MOSS_BLOCK) || state.is(Blocks.PALE_MOSS_BLOCK) || state.is(Blocks.SAND) || state.is(Blocks.SNOW_BLOCK);
	}

	/**
	 * The outside of the logs taken together, pushed out by `out`: every log face with no log of the tree beyond it, as
	 * four corners (x,y,z each). Faces between two logs are left out, so the tree shades as one solid shape with no seams.
	 */
	private static float[] surface(long[] group, float out) {
		Set<Long> in = new HashSet<>();
		for (long key : group) {
			in.add(key);
		}
		int[][] dirs = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
		List<Float> quads = new ArrayList<>();
		for (long key : group) {
			int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
			for (int[] d : dirs) {
				if (in.contains(BlockPos.asLong(x + d[0], y + d[1], z + d[2]))) {
					continue;
				}
				int axis = d[0] != 0 ? 0 : d[1] != 0 ? 1 : 2;
				int u = (axis + 1) % 3, v = (axis + 2) % 3;
				float[] base = {x, y, z};
				if (d[axis] > 0) {
					base[axis] += 1;
				}
				base[axis] += d[axis] * out;
				int[][] corners = {{0, 0}, {1, 0}, {1, 1}, {0, 1}};
				for (int[] c : corners) {
					float[] p = base.clone();
					p[u] += c[0];
					p[v] += c[1];
					quads.add(p[0]);
					quads.add(p[1]);
					quads.add(p[2]);
				}
			}
		}
		float[] result = new float[quads.size()];
		for (int i = 0; i < result.length; i++) {
			result[i] = quads.get(i);
		}
		return result;
	}

	// The list, kept in config/void-trees.txt: place, number, x, y, z, logs (tab between).

	private static String place() {
		Minecraft mc = Minecraft.getInstance();
		String where = mc.getSingleplayerServer() != null ? "world:" + mc.getSingleplayerServer().getWorldData().getLevelName()
			: mc.getCurrentServer() != null ? "server:" + mc.getCurrentServer().ip.toLowerCase(Locale.ROOT) : "unknown";
		// ResourceKey[minecraft:dimension / minecraft:overworld] -> minecraft:overworld
		String dimension = mc.level == null ? "" : mc.level.dimension().toString();
		dimension = dimension.substring(dimension.lastIndexOf(' ') + 1).replace("]", "");
		return where + " " + dimension;
	}

	private static Path file() {
		return FabricLoader.getInstance().getConfigDir().resolve("void-trees.txt");
	}

	private static synchronized LinkedHashMap<Long, int[]> list(String place) {
		if (!loaded) {
			loaded = true;
			try {
				if (Files.exists(file())) {
					for (String line : Files.readAllLines(file(), StandardCharsets.UTF_8)) {
						String[] p = line.split("\t");
						if (p.length >= 6 && !line.startsWith("#")) {
							LISTS.computeIfAbsent(p[0], k -> new LinkedHashMap<>()).put(
								BlockPos.asLong(Integer.parseInt(p[2]), Integer.parseInt(p[3]), Integer.parseInt(p[4])),
								new int[] {Integer.parseInt(p[1]), Integer.parseInt(p[5])});
						}
					}
				}
			} catch (IOException | RuntimeException e) {
				PathWalkerClient.LOGGER.error("[trees] could not read {}", file(), e);
			}
		}
		return LISTS.computeIfAbsent(place, k -> new LinkedHashMap<>());
	}

	private static synchronized void save() {
		List<String> lines = new ArrayList<>();
		lines.add("# Void tree list: place, number, x, y, z, logs. Shift + right-click a log with the Tree Overlay on to add or remove a tree.");
		LISTS.forEach((place, list) -> list.forEach((foot, v) -> lines.add(String.join("\t", place, String.valueOf(v[0]),
			String.valueOf(BlockPos.getX(foot)), String.valueOf(BlockPos.getY(foot)), String.valueOf(BlockPos.getZ(foot)), String.valueOf(v[1])))));
		try {
			Files.write(file(), lines, StandardCharsets.UTF_8);
		} catch (IOException e) {
			PathWalkerClient.LOGGER.error("[trees] could not write {}", file(), e);
		}
	}

	private static void say(String text) {
		Minecraft mc = Minecraft.getInstance();
		PathWalkerClient.LOGGER.info("[trees] {}", text);
		if (mc.player != null) {
			mc.player.sendSystemMessage(Component.literal(PathWalkerClient.TAG + text));
		}
	}

	// Drawing.

	private static void extract() {
		Minecraft mc = Minecraft.getInstance();
		List<Tree> shown = trees;
		List<long[]> gone = growing;
		if (!on || mc.player == null || mc.gui.hud.isHidden() || shown.isEmpty() && gone.isEmpty()) {
			return;
		}
		try (var collection = mc.levelExtractor.collectPerFrameMainThreadGizmos()) {
			var view = Gizmos.addGizmo(new View(shown, gone, color, numbers, others, mc.player.getX(), mc.player.getY(), mc.player.getZ(), reach + 8,
				System.nanoTime() / 1.0E9));
			if (through) {
				view.setAlwaysOnTop();
			}
		}
	}

	private record View(List<Tree> trees, List<long[]> gone, int rgb, boolean numbers, boolean others, double px, double py, double pz, double far,
		double seconds) implements Gizmo {
		@Override
		public void emit(GizmoPrimitives g, float alpha) {
			// The glow breathes slowly: the fill a little stronger and weaker, a soft shell round it.
			double pulse = 0.5 + 0.5 * Math.sin(seconds * 2.6);
			int listedFill = argb(rgb, alpha * (0.34 + 0.12 * pulse));
			int listedHalo = argb(rgb, alpha * (0.10 + 0.08 * pulse));
			int otherFill = argb(OTHER, alpha * 0.13);
			for (Tree tree : trees) {
				double distance = Math.sqrt(tree.top().distanceToSqr(px, py, pz));
				if (distance > far || !tree.listed() && !others) {
					continue;
				}
				// Fainter within a few blocks, so a tree you stand in (chopping it) does not cover the screen.
				double near = Math.clamp((distance - 2.0) / 6.0, 0.35, 1.0);
				quads(g, tree.surface(), tree.listed() ? fade(listedFill, near) : fade(otherFill, near));
				if (tree.listed()) {
					quads(g, tree.halo(), fade(listedHalo, near));
					if (numbers) {
						label(g, tree.top(), "#" + tree.number(), distance);
					}
				}
			}
			for (long[] t : gone) {
				BlockPos foot = BlockPos.of(t[0]);
				double distance = Math.sqrt(net.minecraft.world.phys.Vec3.atCenterOf(foot).distanceToSqr(px, py, pz));
				if (distance > far) {
					continue;
				}
				float x = foot.getX(), y = foot.getY(), z = foot.getZ();
				float[] cube = surface(new long[] {t[0]}, 0.003F);
				quads(g, cube, listedFill);
				if (numbers) {
					label(g, new Vec3(x + 0.5, y + 1.8, z + 0.5), "#" + t[1] + " growing", distance);
				}
			}
		}

		private void label(GizmoPrimitives g, Vec3 at, String text, double distance) {
			// About the same size on screen near and far (smaller close by, bigger further off).
			float scale = (float) Math.clamp(distance * 0.12, 0.3, 4.0);
			g.addText(at, text, TextGizmo.Style.forColorAndCentered(argb(0xFFFFFF, 1.0)).withScale(scale));
		}

		private static int fade(int argb, double share) {
			return (Math.max(1, (int) ((argb >>> 24) * share)) << 24) | (argb & 0xFFFFFF);
		}

		private static void quads(GizmoPrimitives g, float[] q, int color) {
			for (int k = 0; k + 11 < q.length; k += 12) {
				Vec3 a = new Vec3(q[k], q[k + 1], q[k + 2]), b = new Vec3(q[k + 3], q[k + 4], q[k + 5]);
				Vec3 c = new Vec3(q[k + 6], q[k + 7], q[k + 8]), d = new Vec3(q[k + 9], q[k + 10], q[k + 11]);
				g.addQuad(a, b, c, d, color);
				g.addQuad(d, c, b, a, color);
			}
		}
	}

	private static int argb(int rgb, double alpha) {
		return (Math.clamp((int) (alpha * 254), 1, 254) << 24) | (rgb & 0xFFFFFF);
	}
}
