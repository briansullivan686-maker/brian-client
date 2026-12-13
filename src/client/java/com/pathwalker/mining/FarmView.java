package com.pathwalker.mining;

import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.Gizmo;
import net.minecraft.gizmos.GizmoPrimitives;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.world.phys.Vec3;

/**
 * What the harvest engine (HarvestEngine) shows in the world while it farms, each part on its own switch:
 * the field: its edge (the ground it never steps off) as a pale line just over the crops' tops, a faint curtain under it
 * (a low dark wall was lost among the crops);
 * the targets: the grown crops the swing now going is aimed at, each boxed in pale blue (gold was lost on the wheat),
 * fading in as they are picked;
 * the next step: a ring on the ground where the next step will land, drawn as the step is chosen.
 * Drawn only while it farms and the HUD is shown.
 */
public final class FarmView {
	private static final int EDGE = 0xA8DCFF;
	private static final int TARGET = 0x8FD3FF;
	private static final int STEP = 0xF4F1E8;
	private static final double VIEW = 48.0;

	/** The field's edge: x1, z1, x2, z2, y per edge. */
	private static volatile float[] field = new float[0];
	/** The crops the sweep is aimed at (BlockPos keys) and when they were picked (System.nanoTime). */
	private static volatile long[] targets = new long[0];
	private static volatile long targetsSince;
	/** Where the next step lands (null: none) and when it was chosen. */
	private static volatile Vec3 step;
	private static volatile long stepSince;
	private static volatile boolean showField;
	private static volatile boolean showTargets;
	private static volatile boolean on;

	private FarmView() {
	}

	public static void register() {
		LevelExtractionEvents.END_EXTRACTION.register(context -> extract());
	}

	/** Whether it is drawn at all (farming), and which parts. */
	public static void show(boolean farming, boolean fieldOn, boolean targetsOn) {
		on = farming;
		showField = fieldOn;
		showTargets = targetsOn;
	}

	public static void field(float[] edges) {
		field = edges;
	}

	public static void targets(long[] keys) {
		targets = keys;
		targetsSince = System.nanoTime();
	}

	public static void step(Vec3 at) {
		step = at;
		stepSince = System.nanoTime();
	}

	public static void clear() {
		field = new float[0];
		targets = new long[0];
		step = null;
	}

	private static void extract() {
		Minecraft mc = Minecraft.getInstance();
		if (!on || mc.player == null || mc.gui.hud.isHidden()) {
			return;
		}
		long now = System.nanoTime();
		try (var collection = mc.levelExtractor.collectPerFrameMainThreadGizmos()) {
			Gizmos.addGizmo(new View(showField ? field : new float[0], showTargets ? targets : new long[0], (now - targetsSince) / 1.0E9,
				showTargets ? step : null, (now - stepSince) / 1.0E9, mc.player.getX(), mc.player.getZ(), now / 1.0E9));
		}
	}

	private record View(float[] edges, long[] targets, double targetAge, Vec3 step, double stepAge, double px, double pz, double seconds) implements Gizmo {
		@Override
		public void emit(GizmoPrimitives g, float alpha) {
			// The field's edge: a line just over the crops, a shimmer running along it, a faint curtain down to the ground.
			for (int k = 0; k + 4 < edges.length; k += 5) {
				double x1 = edges[k], z1 = edges[k + 1], x2 = edges[k + 2], z2 = edges[k + 3], y = edges[k + 4];
				double mx = (x1 + x2) * 0.5, mz = (z1 + z2) * 0.5;
				double distance = Math.hypot(mx - px, mz - pz);
				if (distance > VIEW) {
					continue;
				}
				double fade = alpha * Math.min(1.0, (VIEW - distance) / 12.0);
				double shimmer = 0.7 + 0.3 * Math.sin(seconds * 2.4 - (mx + mz) * 0.22);
				double top = y + 1.15;
				int curtain = argb(EDGE, 0.10 * shimmer * fade);
				Vec3 a = new Vec3(x1, y + 0.05, z1), c = new Vec3(x2, y + 0.05, z2), d = new Vec3(x2, top, z2), e = new Vec3(x1, top, z1);
				g.addQuad(a, c, d, e, curtain);
				g.addQuad(e, d, c, a, curtain);
				g.addLine(e, d, argb(EDGE, 0.75 * fade * shimmer), 2.5F);
			}
			// The targets: a pale blue box round each crop, fading in over a fifth of a second.
			double in = Math.min(1.0, targetAge / 0.2);
			int line = argb(TARGET, alpha * in * 0.8);
			int fill = argb(TARGET, alpha * in * 0.10);
			for (long key : targets) {
				double x0 = BlockPos.getX(key) + 0.1, y0 = BlockPos.getY(key) + 0.02, z0 = BlockPos.getZ(key) + 0.1;
				double x1 = x0 + 0.8, y1 = y0 + 0.96, z1 = z0 + 0.8;
				Vec3[] c = {
					new Vec3(x0, y0, z0), new Vec3(x1, y0, z0), new Vec3(x1, y0, z1), new Vec3(x0, y0, z1),
					new Vec3(x0, y1, z0), new Vec3(x1, y1, z0), new Vec3(x1, y1, z1), new Vec3(x0, y1, z1)};
				for (int i = 0; i < 4; i++) {
					g.addLine(c[i], c[(i + 1) % 4], line, 1.8F);
					g.addLine(c[4 + i], c[4 + (i + 1) % 4], line, 1.8F);
					g.addLine(c[i], c[4 + i], line, 1.8F);
				}
				g.addQuad(c[7], c[6], c[5], c[4], fill);
				g.addQuad(c[4], c[5], c[6], c[7], fill);
			}
			// The next step: a ring on the ground, opening out as it is chosen and fading after a second.
			if (step != null && stepAge < 1.4) {
				double grow = Math.min(1.0, stepAge / 0.25);
				double fade = alpha * (stepAge < 0.9 ? 1.0 : 1.0 - (stepAge - 0.9) / 0.5);
				double r = 0.18 + 0.2 * grow;
				int color = argb(STEP, 0.8 * fade);
				Vec3 last = null;
				for (int i = 0; i <= 24; i++) {
					double t = i * Math.PI * 2.0 / 24.0;
					Vec3 p = new Vec3(step.x + Math.cos(t) * r, step.y + 0.03, step.z + Math.sin(t) * r);
					if (last != null) {
						g.addLine(last, p, color, 2.5F);
					}
					last = p;
				}
			}
		}
	}

	private static int argb(int rgb, double alpha) {
		return (Math.clamp((int) (alpha * 254), 1, 254) << 24) | (rgb & 0xFFFFFF);
	}
}
