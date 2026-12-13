package com.pathwalker.mining;

import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.Gizmo;
import net.minecraft.gizmos.GizmoPrimitives;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.world.phys.Vec3;

/**
 * What a miner on the mining engine (MiningEngine) shows in the world while it mines: the block being mined, filled in
 * blue, a little brighter as it breaks. Drawn only while it mines and the HUD is shown.
 */
public final class MineView {
	private static final int NOW = 0x6EE7C8;

	private static volatile BlockPos now;
	private static volatile double share;

	private MineView() {
	}

	public static void register() {
		LevelExtractionEvents.END_EXTRACTION.register(context -> extract());
	}

	/** The block being mined (null: none) and how far it has got, 0 to 1. */
	public static void show(BlockPos mining, double broken) {
		now = mining;
		share = broken;
	}

	public static void clear() {
		now = null;
	}

	private static void extract() {
		Minecraft mc = Minecraft.getInstance();
		BlockPos a = now;
		if (mc.player == null || mc.gui.hud.isHidden() || a == null) {
			return;
		}
		// The view turns every frame and the block is picked once a tick: at a quick turn the crosshair is already off
		// the block for part of a tick. Drawn only while the crosshair, as this frame has it, is on the block.
		if (!(mc.player.pick(6.0, 1.0F, false) instanceof net.minecraft.world.phys.BlockHitResult hit)
			|| hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK || !hit.getBlockPos().equals(a)) {
			return;
		}
		try (var collection = mc.levelExtractor.collectPerFrameMainThreadGizmos()) {
			// Drawn over everything: seen through blocks too.
			Gizmos.addGizmo(new View(a, share)).setAlwaysOnTop();
		}
	}

	private record View(BlockPos now, double share) implements Gizmo {
		@Override
		public void emit(GizmoPrimitives g, float alpha) {
			double x = now.getX(), y = now.getY(), z = now.getZ();
			double b = Math.clamp(share, 0.0, 1.0);
			fill(g, x - 0.003, y - 0.003, z - 0.003, x + 1.003, y + 1.003, z + 1.003, argb(NOW, alpha * (0.06 + 0.07 * b)));
			box(g, x - 0.004, y - 0.004, z - 0.004, x + 1.004, y + 1.004, z + 1.004, argb(NOW, alpha * 0.9), 2.2F);
		}

		private static void box(GizmoPrimitives g, double x0, double y0, double z0, double x1, double y1, double z1, int color, float width) {
			Vec3[] c = corners(x0, y0, z0, x1, y1, z1);
			for (int i = 0; i < 4; i++) {
				g.addLine(c[i], c[(i + 1) % 4], color, width);
				g.addLine(c[4 + i], c[4 + (i + 1) % 4], color, width);
				g.addLine(c[i], c[4 + i], color, width);
			}
		}

		private static void fill(GizmoPrimitives g, double x0, double y0, double z0, double x1, double y1, double z1, int color) {
			Vec3[] c = corners(x0, y0, z0, x1, y1, z1);
			int[][] faces = {{0, 1, 2, 3}, {4, 5, 6, 7}, {0, 1, 5, 4}, {1, 2, 6, 5}, {2, 3, 7, 6}, {3, 0, 4, 7}};
			for (int[] f : faces) {
				g.addQuad(c[f[0]], c[f[1]], c[f[2]], c[f[3]], color);
				g.addQuad(c[f[3]], c[f[2]], c[f[1]], c[f[0]], color);
			}
		}

		private static Vec3[] corners(double x0, double y0, double z0, double x1, double y1, double z1) {
			return new Vec3[] {
				new Vec3(x0, y0, z0), new Vec3(x1, y0, z0), new Vec3(x1, y0, z1), new Vec3(x0, y0, z1),
				new Vec3(x0, y1, z0), new Vec3(x1, y1, z0), new Vec3(x1, y1, z1), new Vec3(x0, y1, z1)};
		}
	}

	private static int argb(int rgb, double alpha) {
		return (Math.clamp((int) (alpha * 254), 1, 254) << 24) | (rgb & 0xFFFFFF);
	}
}
