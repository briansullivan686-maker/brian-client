package com.pathwalker.mining;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.Gizmo;
import net.minecraft.gizmos.GizmoPrimitives;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/**
 * Sand that has been dug and is waiting to come back: a block seen as sand and then as sandstone is outlined in red until it
 * is sand again. Mining over a spot still outlined gets nothing, so the outlines show where the loops come round too soon.
 * Only a change seen happening counts, so the desert's own sandstone is never outlined.
 */
public final class MinedBlocks {
	/** What is dug and what it turns into: the walking miner's (WalkBlocks), sand until one has started. */
	private static WalkBlocks blocks = SandMiner.SAND;

	/** The blocks of the walking miner starting now. */
	public static void use(WalkBlocks of) {
		blocks = of;
	}

	/** How far round the player the ground is watched, in blocks. */
	private static final int WATCH = 6;
	/** Outlines further off than this are dropped (the block is no longer watched, so its regrowth would not be seen). */
	private static final double KEEP = 40.0;
	private static final int COLOR = 0xFF3030;

	private static final byte OTHER = 0, SAND = 1, DUG = 2;
	private static final Long2ByteOpenHashMap seen = new Long2ByteOpenHashMap();
	private static final LongOpenHashSet dug = new LongOpenHashSet();
	private static volatile long[] shown = new long[0];
	/** Sand seen turning to sandstone round the player since the count was last reset: the sand dug. */
	private static int count;

	private MinedBlocks() {
	}

	public static void register() {
		LevelExtractionEvents.END_EXTRACTION.register(context -> extract());
	}

	/** Whether the block at key (BlockPos.asLong) is sand it saw dug, sandstone now until it grows back. */
	public static boolean isDug(long key) {
		return dug.contains(key);
	}

	public static int count() {
		return count;
	}

	public static void resetCount() {
		count = 0;
	}

	/**
	 * Once a tick: while watched, the ground round the player looked at and what changed noted (the count); while shown too,
	 * the outlines drawn.
	 */
	public static void tick(boolean watch, boolean show) {
		Minecraft mc = Minecraft.getInstance();
		if (!watch || mc.player == null || mc.level == null) {
			if (!seen.isEmpty() || !dug.isEmpty()) {
				seen.clear();
				dug.clear();
				shown = new long[0];
			}
			return;
		}
		int px = mc.player.getBlockX(), py = mc.player.getBlockY(), pz = mc.player.getBlockZ();
		BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
		for (int dx = -WATCH; dx <= WATCH; dx++) {
			for (int dz = -WATCH; dz <= WATCH; dz++) {
				// The ground under the feet, and a block up or down for a step.
				for (int y = py - 2; y <= py + (blocks.raised() ? 1 : 0); y++) {
					at.set(px + dx, y, pz + dz);
					net.minecraft.world.level.block.state.BlockState state = mc.level.getBlockState(at);
					Block block = state.getBlock();
					byte now = blocks.breaks().test(state) ? SAND : blocks.placeholder().test(state) ? DUG : OTHER;
					long key = at.asLong();
					byte before = seen.getOrDefault(key, OTHER);
					if (now == DUG && (before == SAND || dug.contains(key))) {
						if (dug.add(key)) {
							count++;
						}
					} else {
						dug.remove(key);
					}
					if (now == OTHER) {
						// Dug sand is air for a moment on this side before the server's sandstone arrives: still the sand it was, or
						// the change was never seen and the block neither counted nor outlined (s67: a tenth of the sand missed).
						if (!(before == SAND && block == Blocks.AIR)) {
							seen.remove(key);
						}
					} else {
						seen.put(key, now);
					}
				}
			}
		}
		// What has gone out of sight is forgotten: its regrowth would not be seen.
		LongArrayList far = new LongArrayList();
		for (long key : dug) {
			if (Math.abs(BlockPos.getX(key) - px) > KEEP || Math.abs(BlockPos.getZ(key) - pz) > KEEP) {
				far.add(key);
			}
		}
		for (int i = 0; i < far.size(); i++) {
			dug.remove(far.getLong(i));
		}
		if (seen.size() > 40000) {
			seen.long2ByteEntrySet().removeIf(e -> Math.abs(BlockPos.getX(e.getLongKey()) - px) > WATCH + 2 || Math.abs(BlockPos.getZ(e.getLongKey()) - pz) > WATCH + 2);
		}
		shown = show ? dug.toLongArray() : new long[0];
	}

	private static void extract() {
		Minecraft mc = Minecraft.getInstance();
		long[] blocks = shown;
		if (blocks.length == 0 || mc.player == null || mc.gui.hud.isHidden()) {
			return;
		}
		try (var collection = mc.levelExtractor.collectPerFrameMainThreadGizmos()) {
			Gizmos.addGizmo(new Outlines(blocks));
		}
	}

	/** A red frame round each block, a hair outside it so the block's own faces do not hide it, and a faint red top. */
	private record Outlines(long[] blocks) implements Gizmo {
		private static final double OUT = 0.004;

		@Override
		public void emit(GizmoPrimitives g, float alpha) {
			int line = argb(COLOR, alpha * 0.95);
			int fill = argb(COLOR, alpha * 0.18);
			for (long key : blocks) {
				double x0 = BlockPos.getX(key) - OUT, y0 = BlockPos.getY(key) - OUT, z0 = BlockPos.getZ(key) - OUT;
				double x1 = x0 + 1 + 2 * OUT, y1 = y0 + 1 + 2 * OUT, z1 = z0 + 1 + 2 * OUT;
				Vec3[] c = {
					new Vec3(x0, y0, z0), new Vec3(x1, y0, z0), new Vec3(x1, y0, z1), new Vec3(x0, y0, z1),
					new Vec3(x0, y1, z0), new Vec3(x1, y1, z0), new Vec3(x1, y1, z1), new Vec3(x0, y1, z1)};
				for (int i = 0; i < 4; i++) {
					g.addLine(c[i], c[(i + 1) % 4], line, 2.5F);
					g.addLine(c[4 + i], c[4 + (i + 1) % 4], line, 2.5F);
					g.addLine(c[i], c[4 + i], line, 2.5F);
				}
				g.addQuad(c[4], c[5], c[6], c[7], fill);
				g.addQuad(c[7], c[6], c[5], c[4], fill);
			}
		}
	}

	private static int argb(int rgb, double alpha) {
		return (Math.clamp((int) (alpha * 254), 1, 254) << 24) | (rgb & 0xFFFFFF);
	}
}
