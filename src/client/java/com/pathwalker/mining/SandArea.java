package com.pathwalker.mining;

import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.gizmos.Gizmo;
import net.minecraft.gizmos.GizmoPrimitives;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.world.phys.Vec3;

/**
 * The Sand Miner's area drawn in the world while it digs: the edge of the sand it mapped out at the start (the field it
 * never leaves) as a low smoky wall, dark as the client's own grounds, deepest where it meets the ground and fading
 * upwards, with a shimmer running along it. Edges round cacti and rocks inside the area are left out: only its outline is drawn.
 */
public final class SandArea {
	/** Drawn out to this far from the player, fading over the last FADE blocks. */
	private static final double VIEW = 72.0;
	private static final double FADE = 20.0;
	private static final int COLOR = 0x0B0C0E;
	private static final int GLOW = 0x1A1C20;
	/** The wall's bands, from the ground up: their tops, in blocks, and how strong each is. */
	private static final double[] BAND_TOP = {0.3, 0.75, 1.35};
	private static final double[] BAND_ALPHA = {0.55, 0.30, 0.12};

	/** Each edge: x1, z1, x2, z2, y (the feet's height along it). */
	private static volatile float[] edges = new float[0];
	private static volatile boolean shown;

	private SandArea() {
	}

	public static void register() {
		LevelExtractionEvents.END_EXTRACTION.register(context -> extract());
	}

	public static void set(float[] outline) {
		edges = outline;
	}

	public static void clear() {
		edges = new float[0];
	}

	public static void show(boolean on) {
		shown = on;
	}

	private static void extract() {
		Minecraft mc = Minecraft.getInstance();
		float[] outline = edges;
		if (!shown || outline.length == 0 || mc.player == null || mc.gui.hud.isHidden()) {
			return;
		}
		try (var collection = mc.levelExtractor.collectPerFrameMainThreadGizmos()) {
			Gizmos.addGizmo(new Wall(outline, mc.player.getX(), mc.player.getZ(), System.nanoTime() / 1.0E9));
		}
	}

	private record Wall(float[] edges, double px, double pz, double seconds) implements Gizmo {
		@Override
		public void emit(GizmoPrimitives g, float alpha) {
			for (int k = 0; k + 4 < edges.length; k += 5) {
				double x1 = edges[k], z1 = edges[k + 1], x2 = edges[k + 2], z2 = edges[k + 3], y = edges[k + 4];
				double mx = (x1 + x2) * 0.5, mz = (z1 + z2) * 0.5;
				double distance = Math.hypot(mx - px, mz - pz);
				if (distance > VIEW) {
					continue;
				}
				double fade = alpha * Math.min(1.0, (VIEW - distance) / FADE);
				// A shimmer that runs round the outline.
				double shimmer = 0.7 + 0.3 * Math.sin(seconds * 2.4 - (mx + mz) * 0.22);
				double bottom = y + 0.02;
				for (int b = 0; b < BAND_TOP.length; b++) {
					double lo = b == 0 ? bottom : y + BAND_TOP[b - 1];
					double hi = y + BAND_TOP[b];
					int color = argb(COLOR, BAND_ALPHA[b] * shimmer * fade);
					Vec3 a = new Vec3(x1, lo, z1), c = new Vec3(x2, lo, z2), d = new Vec3(x2, hi, z2), e = new Vec3(x1, hi, z1);
					// Both faces, so it shows from inside the area and out.
					g.addQuad(a, c, d, e, color);
					g.addQuad(e, d, c, a, color);
				}
				g.addLine(new Vec3(x1, bottom, z1), new Vec3(x2, bottom, z2), argb(GLOW, 0.95 * fade * (0.8 + 0.2 * shimmer)), 3.0F);
				g.addLine(new Vec3(x1, y + BAND_TOP[BAND_TOP.length - 1], z1), new Vec3(x2, y + BAND_TOP[BAND_TOP.length - 1], z2), argb(COLOR, 0.25 * fade * shimmer), 1.5F);
			}
		}
	}

	private static int argb(int rgb, double alpha) {
		return (Math.clamp((int) (alpha * 254), 1, 254) << 24) | (rgb & 0xFFFFFF);
	}
}
